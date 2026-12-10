package com.xiaomi.eagle.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * V2 协议服务：收单、幂等、单飞、取消、恢复。这里不执行任何模型/工具。
 *
 * <p>调用顺序是刻意的：
 * <ol>
 *   <li>参数与摘要 —— 摘要基于原始提交（不含草案合并），保证同一请求重试哈希稳定；</li>
 *   <li>幂等查重 —— 同 (owner, requestId) 同摘要直接返回原记录并允许订阅；</li>
 *   <li>G2 授权预检 —— 越权在 HTTP 层 403，不收单；</li>
 *   <li>单飞占位 —— 同会话第二个请求 409，不同会话互不影响；</li>
 *   <li>草案领取 —— 版本不匹配/过期立即 409，要求用户重新确认；</li>
 *   <li>落库 + 固定配置快照 + 异步入队。</li>
 * </ol>
 */
@Slf4j
public class AiRequestService {

    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    private static final int MAX_QUESTION = 2000;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AiRequestStore store;
    private final AiEventJournal journal;
    private final AiSessionGate sessionGate;
    private final RouteScopeGate routeGate;
    private final AiRouteDraftStore drafts;
    private final AiConfigPinner pinner;
    private final AiResultSink sink;
    private final AiActiveRunRegistry registry;
    private final Supplier<Instant> clock;
    private final boolean deferNaturalDraftDiscard;
    private final Consumer<String> distributedCancel;

    /** 由装配层注入（executor::submit）；测试可注入同步/计数实现。 */
    private volatile Consumer<String> dispatcher = id -> {
    };

    public AiRequestService(AiRequestStore store, AiEventJournal journal, AiSessionGate sessionGate,
                            RouteScopeGate routeGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                            AiResultSink sink, AiActiveRunRegistry registry) {
        this(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry, Instant::now, false);
    }

    public AiRequestService(AiRequestStore store, AiEventJournal journal, AiSessionGate sessionGate,
                            RouteScopeGate routeGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                            AiResultSink sink, AiActiveRunRegistry registry, Supplier<Instant> clock) {
        this(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry, clock, false);
    }

    public AiRequestService(AiRequestStore store, AiEventJournal journal, AiSessionGate sessionGate,
                            RouteScopeGate routeGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                            AiResultSink sink, AiActiveRunRegistry registry, Supplier<Instant> clock,
                            boolean deferNaturalDraftDiscard) {
        this(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry,
                clock, deferNaturalDraftDiscard, id -> {});
    }

    public AiRequestService(AiRequestStore store, AiEventJournal journal, AiSessionGate sessionGate,
                            RouteScopeGate routeGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                            AiResultSink sink, AiActiveRunRegistry registry, Supplier<Instant> clock,
                            boolean deferNaturalDraftDiscard, Consumer<String> distributedCancel) {
        this.store = store;
        this.journal = journal;
        this.sessionGate = sessionGate;
        this.routeGate = routeGate;
        this.drafts = drafts;
        this.pinner = pinner;
        this.sink = sink;
        this.registry = registry;
        this.clock = clock == null ? Instant::now : clock;
        this.deferNaturalDraftDiscard = deferNaturalDraftDiscard;
        this.distributedCancel = distributedCancel;
    }

    public void setDispatcher(Consumer<String> dispatcher) {
        this.dispatcher = dispatcher == null ? id -> {
        } : dispatcher;
    }

    /**
     * 收单。返回 {@code created=false} 表示命中幂等（同 ID 同内容），调用方应直接订阅。
     */
    public AiV2Models.Submission submit(String ownerHash, AiV2Models.SubmitCommand command) {
        validate(ownerHash, command);
        // ① G1 以提交内容摘要识别同一请求的幂等重试。
        String digest = AiV2Exception.digest(command);

        Optional<AiRequestRecord> existing = store.findByOwnerAndRequestId(ownerHash, command.requestId());
        if (existing.isPresent()) {
            return idempotent(existing.get(), command, digest);
        }

        AiV2Models.RouteIntent intent = intentOf(command);
        // G2 授权预检：数据集越权必须立刻 403（BusinessException 直接冒泡）。
        String datasetKey = routeGate.authorizeOnly(intent);

        // ② 按会话限制并行提交，避免两个请求同时改写会话上下文。
        if (!sessionGate.acquire(ownerHash, command.sessionId(), command.requestId())) {
            throw AiV2Exception.conflict("SESSION_BUSY", "该会话已有进行中的请求，请先等待或取消");
        }
        boolean inserted = false;
        try {
            Optional<AiRequestRecord> active = store.findActiveBySession(ownerHash, command.sessionId());
            if (active.isPresent() && !active.get().getRequestId().equals(command.requestId())) {
                throw AiV2Exception.conflict("SESSION_BUSY",
                        "该会话已有进行中的请求 " + active.get().getRequestId());
            }

            AiV2Models.ClarificationDraft claimed = claimDraft(command);
            AiV2Models.RouteIntent resolvedIntent = mergeIntent(intent, command, claimed);
            if (datasetKey != null && resolvedIntent.datasetKey() == null) {
                // 数据集以授权结果为准；平台/日期原样保留，不能在这里被换成空列表
                resolvedIntent = new AiV2Models.RouteIntent(resolvedIntent.question(), resolvedIntent.task(),
                        resolvedIntent.sku(), resolvedIntent.category(), datasetKey,
                        resolvedIntent.startDate(), resolvedIntent.endDate(), resolvedIntent.conditional(),
                        resolvedIntent.platforms());
            }

            AiConfigPinner.Pinned pinned = pinner.pin();
            AiRequestRecord record = newRecord(ownerHash, command, digest, resolvedIntent, claimed, pinned);
            // ③ 先落库，再提交给异步执行器。
            record = store.insert(record);
            inserted = true;
            try {
                dispatcher.accept(record.getId());
            } catch (RuntimeException e) {
                // 已落库：入队失败不能把请求变成孤儿，PENDING 会在下次启动/重试时被抢占。
                log.warn("ai.v2 dispatch failed requestId={} type={} msg={}", record.getRequestId(),
                        e.getClass().getSimpleName(), e.getMessage());
            }
            return new AiV2Models.Submission(record, true);
        } catch (AiV2Exception.DuplicateRequestException e) {
            // 并发提交同一 requestId：另一个线程已插入，按幂等路径返回。
            AiRequestRecord raced = store.findByOwnerAndRequestId(ownerHash, command.requestId())
                    .orElseThrow(() -> AiV2Exception.conflict("REQUEST_IN_PROGRESS", "请求正在创建，请稍后重试"));
            return idempotent(raced, command, digest);
        } finally {
            if (!inserted) {
                sessionGate.release(ownerHash, command.sessionId(), command.requestId());
            }
        }
    }

    /** 显式取消：PENDING/RUNNING → CANCELLED；已终态幂等返回现状。 */
    public AiV2Models.RequestView cancel(String ownerHash, String requestId, String reasonCode) {
        AiRequestRecord record = require(ownerHash, requestId);
        if (record.terminal()) {
            return view(record);
        }
        String code = reasonCode == null || reasonCode.isBlank() ? "USER_CANCELLED" : reasonCode;
        Instant now = clock.get();
        AiRunContext context = registry == null ? null : registry.get(ownerHash, requestId);
        boolean cancelled = store.cancel(record.getId(), code, "用户取消",
                context == null ? null : context.modelCalls(),
                context == null ? null : context.toolCalls(), now);
        if (!cancelled) {
            // 成功/失败先提交：不覆盖既有终态，直接返回现状。
            return view(require(ownerHash, requestId));
        }
        sessionGate.release(ownerHash, record.getSessionId(), requestId);
        if (registry != null) {
            registry.cancel(ownerHash, requestId, code);
        }
        // ① 校验归属且数据库取消成功后，才广播唯一的内部主键。
        distributedCancel.accept(record.getId());
        sink.finish(record, AiRequestStatus.CANCELLED.name(), code, "用户取消");
        journal.appendTerminal(record.getId(), record.getSessionId(), "cancelled", message(code, "已停止生成"));
        log.info("ai.v2 cancel requestId={} session={} code={}", requestId, record.getSessionId(), code);
        return view(require(ownerHash, requestId));
    }

    public AiV2Models.RequestView status(String ownerHash, String requestId) {
        return view(require(ownerHash, requestId));
    }

    public AiRequestRecord require(String ownerHash, String requestId) {
        return store.findByOwnerAndRequestId(ownerHash, requestId)
                .orElseThrow(() -> AiV2Exception.notFound("REQUEST_NOT_FOUND", "请求不存在"));
    }

    /**
     * 启动恢复：只重新分派 PENDING，并回收「租约已过期」的 RUNNING。
     *
     * <p>不再无差别失败 RUNNING：滚动重启时其他副本仍在有效租约内执行，必须继续跑。
     * 无租约的历史 RUNNING 不在此处自动终结，留待迁移对账，避免旧进程还在写时被误判。
     */
    public AiV2Models.RecoveryReport recoverOnStartup() {
        return recoverOnce();
    }

    /** 周期恢复入口：受限批次扫描过期 RUNNING，再分派 PENDING。 */
    public AiV2Models.RecoveryReport recoverOnce() {
        long started = System.currentTimeMillis();
        Instant now = clock.get();
        int interrupted = reclaimExpired(now, 50);
        int reclaimed = dispatchPending(now, 50);
        long elapsed = System.currentTimeMillis() - started;
        if (interrupted > 0 || reclaimed > 0 || elapsed > 1000L) {
            log.info("ai.v2 recover interrupted={} reclaimed={} durationMs={}", interrupted, reclaimed, elapsed);
        }
        return new AiV2Models.RecoveryReport(interrupted, reclaimed);
    }

    private int reclaimExpired(Instant now, int limit) {
        int interrupted = 0;
        for (AiRequestRecord record : store.findExpiredRunning(now, limit)) {
            String reason = "执行租约过期，原执行者已无法安全继续";
            // ④ 只有 reclaim CAS 成功的实例写唯一 failed 终态；对外仍用内部 UUID + 公开 requestId 契约。
            boolean changed = store.reclaimExpired(record.getId(), now, "INTERRUPTED", reason);
            if (!changed) {
                continue;
            }
            interrupted++;
            AiRequestRecord current = store.findById(record.getId()).orElse(record);
            sink.finish(current, AiRequestStatus.FAILED.name(), "INTERRUPTED", reason);
            journal.appendTerminal(current.getId(), current.getSessionId(), "failed",
                    message("INTERRUPTED", "执行租约过期，本次运行已中断；请用新的 requestId 重试"));
        }
        return interrupted;
    }

    private int dispatchPending(Instant now, int limit) {
        int reclaimed = 0;
        for (AiRequestRecord record : store.findDispatchablePending(now, limit)) {
            dispatcher.accept(record.getId());
            reclaimed++;
        }
        return reclaimed;
    }

    public AiV2Models.RequestView view(AiRequestRecord record) {
        if (record == null) {
            throw AiV2Exception.notFound("REQUEST_NOT_FOUND", "请求不存在");
        }
        return new AiV2Models.RequestView(record.getRequestId(), record.getSessionId(), record.getStatus(),
                record.getLocale(), record.getQuestion(), record.getErrorCode(), record.getReason(),
                record.getSnapshotVersion(), answerOf(record), intOrZero(record.getModelCalls()),
                intOrZero(record.getToolCalls()), record.getAttempts(), record.getCreatedAt(),
                record.getStartedAt(), record.getFinishedAt(), scopeOf(record));
    }

    // ------------------------------------------------------------------ 内部

    private AiV2Models.Submission idempotent(AiRequestRecord record, AiV2Models.SubmitCommand command,
                                             String digest) {
        if (!record.getSessionId().equals(command.sessionId())) {
            throw AiV2Exception.conflict("REQUEST_ID_REUSED", "该 requestId 已用于其他会话");
        }
        if (record.getDigest() != null && !record.getDigest().equals(digest)) {
            throw AiV2Exception.conflict("REQUEST_ID_REUSED", "同一 requestId 的内容与首次提交不一致");
        }
        if (AiRequestStatus.PENDING.name().equals(record.getStatus())) {
            // 上次入队后进程重启/执行器拒绝：重试即重新抢占，PENDING 是唯一可安全重跑的状态。
            dispatcher.accept(record.getId());
        }
        return new AiV2Models.Submission(record, false);
    }

    /** 补参草案：显式带 draftId 才立刻领取；自然语言延续草案时可延迟到路由 Agent 判别后再领取或作废。 */
    private AiV2Models.ClarificationDraft claimDraft(AiV2Models.SubmitCommand command) {
        if (command.draftId() != null || command.draftVersion() != null) {
            AiV2Models.DraftClaim claim = drafts.claim(command.sessionId(), command.draftId(),
                    command.draftVersion(), clock.get());
            if (claim.claimed()) {
                if (claim.degraded()) {
                    log.warn("ai.v2 draft claimed from degraded store session={}", command.sessionId());
                }
                return claim.draft();
            }
            switch (claim.status()) {
                case EXPIRED -> throw AiV2Exception.conflict("DRAFT_EXPIRED",
                        "补参草案已过期，请重新确认查询范围");
                case VERSION_MISMATCH -> throw AiV2Exception.conflict("DRAFT_VERSION_MISMATCH",
                        "候选已更新，请基于最新候选重新确认");
                default -> throw AiV2Exception.conflict("DRAFT_NOT_FOUND", "补参草案不存在或已被使用");
            }
        }
        if (!deferNaturalDraftDiscard) {
            drafts.discard(command.sessionId());
        }
        return null;
    }

    /** 合并草案范围：用户这轮明确给的 sku 优先；否则只认「问题里出现过的候选」，绝不取第一个候选猜。 */
    private AiV2Models.RouteIntent mergeIntent(AiV2Models.RouteIntent base, AiV2Models.SubmitCommand command,
                                               AiV2Models.ClarificationDraft draft) {
        if (draft == null) {
            return base;
        }
        AiV2Models.RouteIntent previous = draft.intent();
        String sku = command.sku();
        if (sku == null) {
            sku = RouteScopeGate.candidateIn(command.question(), draft.candidates());
        }
        if (sku == null) {
            sku = previous.sku();
        }
        LocalDate start = base.startDate() != null ? base.startDate() : previous.startDate();
        LocalDate end = base.endDate() != null ? base.endDate() : previous.endDate();
        // 平台/范围锁定也要合并：少了平台就等于「补参后悄悄放宽成全平台」，
        // 补参前后的两次回答就不是同一范围了（文档要求原任务所需的补充值之外范围不变）。
        List<String> platforms = command.platforms() != null && !command.platforms().isEmpty()
                ? command.platforms() : previous.platforms();
        return new AiV2Models.RouteIntent(command.question(),
                base.task() == null ? previous.task() : base.task(), sku, previous.category(),
                base.datasetKey() != null ? base.datasetKey() : previous.datasetKey(), start, end,
                previous.conditional(), platforms, base.rangeLocked() || previous.rangeLocked());
    }

    /**
     * 提交字段 → G2 路由候选。
     *
     * <p>为什么不复用「临时记录 + {@link RouteHints#fromRecord}」：那条路只能表达单日 date，
     * 会把前端传来的 from/to 和平台筛选悄悄丢掉——页面筛了平台、问答却按全平台统计，
     * 正是本轮要修的「范围没进 L6」。这里逐字段显式映射，缺什么就是缺什么。
     *
     * <p>{@code date} 单独出现时按「截至该日的默认 7 天窗」解释（历史语义）；
     * {@code from/to} 都给了才算页面锁定范围，交给 G2 与问句日期比对冲突。
     */
    private AiV2Models.RouteIntent intentOf(AiV2Models.SubmitCommand command) {
        LocalDate start = command.from();
        LocalDate end = command.to();
        if (start == null && end == null && command.businessDate() != null) {
            end = command.businessDate();
            start = end.minusDays(6);
        }
        return new AiV2Models.RouteIntent(command.question(), "OVERVIEW", command.sku(), null,
                command.datasetKey(), start, end, false, command.platforms(), command.hasRange());
    }

    private AiRequestRecord newRecord(String ownerHash, AiV2Models.SubmitCommand command, String digest,
                                      AiV2Models.RouteIntent intent, AiV2Models.ClarificationDraft draft,
                                      AiConfigPinner.Pinned pinned) {
        AiRequestRecord record = new AiRequestRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerHash(ownerHash);
        record.setSessionId(command.sessionId());
        record.setRequestId(command.requestId());
        record.setQuestion(command.question());
        record.setLocale(command.locale());
        record.setDigest(digest);
        record.setBusinessDate(command.businessDate() == null ? null : command.businessDate().toString());
        record.setSku(intent.sku());
        record.setDatasetKey(intent.datasetKey());
        record.setContextJson(command.contextJson());
        record.setRouteHintJson(RouteHints.encode(intent, command.callerUser()));
        record.setDraftId(draft == null ? command.draftId() : draft.draftId());
        record.setDraftVersion(draft == null ? command.draftVersion() : Long.valueOf(draft.version()));
        record.setSnapshotVersion(pinned == null ? null : pinned.version());
        record.setStatus(AiRequestStatus.PENDING.name());
        record.setCreatedAt(clock.get());
        return record;
    }

    private void validate(String ownerHash, AiV2Models.SubmitCommand command) {
        if (ownerHash == null || ownerHash.isBlank()) {
            throw AiV2Exception.forbidden("OWNER_REQUIRED", "缺少访问者标识");
        }
        if (command == null) {
            throw AiV2Exception.invalid("BAD_REQUEST", "请求体不能为空");
        }
        if (command.sessionId() == null || command.sessionId().isBlank()) {
            throw AiV2Exception.invalid("SESSION_REQUIRED", "sessionId 不能为空");
        }
        if (command.requestId() == null || !REQUEST_ID.matcher(command.requestId()).matches()) {
            throw AiV2Exception.invalid("BAD_REQUEST_ID", "requestId 必须为 8~64 位字母数字或 -_");
        }
        if (command.question().isEmpty() || command.question().length() > MAX_QUESTION) {
            throw AiV2Exception.invalid("BAD_QUESTION", "question 长度必须为 1~2000");
        }
    }

    private Map<String, Object> answerOf(AiRequestRecord record) {
        if (record.getAnswerJson() == null || record.getAnswerJson().isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(record.getAnswerJson(), new com.fasterxml.jackson.core.type.TypeReference<>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * 请求记录里的范围回执。
     *
     * <p>{@code confirmed=false} 表示「提交时记录的范围」，G2 真正冻结后的范围随
     * {@code route_resolved} 事件与回答里的 {@code scope} 下发（那里 confirmed=true）。
     * 两者分开，前端才能显示「已确认范围」而不是把用户填的值当成结论。
     */
    private Map<String, Object> scopeOf(AiRequestRecord record) {
        if (record.getRouteHintJson() == null || record.getRouteHintJson().isBlank()) {
            return Map.of();
        }
        AiV2Models.RouteIntent intent = RouteHints.decode(record.getRouteHintJson(), record);
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("datasetKey", intent.datasetKey());
        scope.put("skus", intent.sku() == null || intent.sku().isBlank()
                ? List.of() : List.of(intent.sku()));
        scope.put("platforms", intent.platforms());
        scope.put("from", intent.startDate() == null ? null : intent.startDate().toString());
        scope.put("to", intent.endDate() == null ? null : intent.endDate().toString());
        scope.put("timezone", com.xiaomi.eagle.query.QueryContext.ZONE.getId());
        scope.put("rangeLocked", intent.rangeLocked());
        scope.put("confirmed", false);
        return scope;
    }

    private int intOrZero(Integer value) {
        return value == null ? 0 : value;
    }

    private Map<String, Object> message(String code, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        data.put("message", message);
        return data;
    }
}
