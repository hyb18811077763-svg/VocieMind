package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.query.QueryContext;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L7 问答 V2 的全部数据合同（不依赖 Spring / JPA / HTTP）。
 *
 * <p>这一层的职责只有「说出协议允许什么」：
 * <ul>
 *   <li>{@link SubmitCommand} 是唯一入口参数，结构化字段（sku/日期/草案版本）与自然语言问题分开；</li>
 *   <li>{@link PinnedRoute} 是 G2 的产物，一旦生成就不能再改（范围 + QueryContext 冻结）；</li>
 *   <li>{@link EngineAnswer} 是既有问答引擎的返回，{@link TrustedFacts} 是 Java 侧从可信字段重组的事实；</li>
 *   <li>{@link NarrativeDraft} 只承载「模型写了什么」，数字是否可信要由 {@link GateReport} 判定。</li>
 * </ul>
 *
 * <p>所有集合字段在紧凑构造器里 {@code copyOf}，避免调用方在计划执行中途改集合。
 */
public final class AiV2Models {

    private AiV2Models() {
    }

    /**
     * 一次问答请求的提交参数。
     *
     * @param draftId      补参时上一轮返回的草案 id；与 draftVersion 一起做原子领取
     * @param draftVersion 草案版本；版本不一致说明用户看到的是旧候选，必须重新确认
     */
    public record SubmitCommand(String sessionId, String requestId, String question, String locale,
                                LocalDate businessDate, String sku, String datasetKey,
                                String contextJson, String draftId, Long draftVersion,
                                LocalDate from, LocalDate to, List<String> platforms,
                                String callerUser) {

        public SubmitCommand {
            question = question == null ? "" : question.trim();
            locale = locale == null || locale.isBlank() ? "zh-CN" : locale.trim();
            contextJson = contextJson == null ? "" : contextJson;
            sku = sku == null || sku.isBlank() ? null : sku.trim();
            datasetKey = datasetKey == null || datasetKey.isBlank() ? null : datasetKey.trim();
            draftId = draftId == null || draftId.isBlank() ? null : draftId.trim();
            platforms = platforms == null ? List.of()
                    : platforms.stream().filter(item -> item != null && !item.isBlank())
                    .map(String::trim).distinct().toList();
            callerUser = callerUser == null || callerUser.isBlank() ? null : callerUser.trim();
        }

        /** 兼容 13 参构造：未显式传入 callerUser。 */
        public SubmitCommand(String sessionId, String requestId, String question, String locale,
                             LocalDate businessDate, String sku, String datasetKey,
                             String contextJson, String draftId, Long draftVersion,
                             LocalDate from, LocalDate to, List<String> platforms) {
            this(sessionId, requestId, question, locale, businessDate, sku, datasetKey, contextJson,
                    draftId, draftVersion, from, to, platforms, null);
        }

        /** 兼容旧调用：没有结构化日期段/平台时等价于「只带 businessDate」。 */
        public SubmitCommand(String sessionId, String requestId, String question, String locale,
                             LocalDate businessDate, String sku, String datasetKey,
                             String contextJson, String draftId, Long draftVersion) {
            this(sessionId, requestId, question, locale, businessDate, sku, datasetKey, contextJson,
                    draftId, draftVersion, null, null, List.of(), null);
        }

        public SubmitCommand withSku(String nextSku) {
            return new SubmitCommand(sessionId, requestId, question, locale, businessDate, nextSku, datasetKey,
                    contextJson, draftId, draftVersion, from, to, platforms, callerUser);
        }

        public SubmitCommand withQuestion(String nextQuestion) {
            return new SubmitCommand(sessionId, requestId, nextQuestion, locale, businessDate, sku, datasetKey,
                    contextJson, draftId, draftVersion, from, to, platforms, callerUser);
        }

        /** 调用方显式给了结构化日期段（而不是只有单日 date）。 */
        public boolean hasRange() {
            return from != null || to != null;
        }

        public boolean supplement() {
            return draftId != null;
        }
    }

    /** 提交结果：{@code created=false} 表示命中幂等，调用方应直接订阅原请求。 */
    public record Submission(AiRequestRecord record, boolean created) {
    }

    /**
     * 路由候选（G2 输入）。task 只允许 Java 注册过的任务名，sku 必须再过目录校验。
     *
     * <p>{@code platforms} 是页面筛选里明确点选的平台；空 = 不限平台。它必须进 QueryContext，
     * 否则「切了平台筛选但问答数字没变」——问答和看板就不是同一口径。
     */
    public record RouteIntent(String question, String task, String sku, String category, String datasetKey,
                              LocalDate startDate, LocalDate endDate, boolean conditional,
                              List<String> platforms, boolean rangeLocked) {

        public RouteIntent {
            question = question == null ? "" : question.trim();
            task = task == null || task.isBlank() ? "OVERVIEW" : task.trim();
            platforms = platforms == null ? List.of()
                    : platforms.stream().filter(item -> item != null && !item.isBlank())
                    .map(String::trim).distinct().toList();
        }

        /** 兼容旧调用：不带平台筛选、范围不算「用户锁定」。 */
        public RouteIntent(String question, String task, String sku, String category, String datasetKey,
                           LocalDate startDate, LocalDate endDate, boolean conditional) {
            this(question, task, sku, category, datasetKey, startDate, endDate, conditional, List.of(), false);
        }

        /** 不带 rangeLocked 的调用：默认「页面日期只是默认值」，问句日期可以覆盖。 */
        public RouteIntent(String question, String task, String sku, String category, String datasetKey,
                           LocalDate startDate, LocalDate endDate, boolean conditional,
                           List<String> platforms) {
            this(question, task, sku, category, datasetKey, startDate, endDate, conditional, platforms, false);
        }

        public RouteIntent withSku(String nextSku) {
            return new RouteIntent(question, task, nextSku, category, datasetKey, startDate, endDate, conditional,
                    platforms, rangeLocked);
        }

        public RouteIntent withRange(LocalDate nextStart, LocalDate nextEnd) {
            return new RouteIntent(question, task, sku, category, datasetKey, nextStart, nextEnd, conditional,
                    platforms, rangeLocked);
        }

        public RouteIntent withPlatforms(List<String> nextPlatforms) {
            return new RouteIntent(question, task, sku, category, datasetKey, startDate, endDate, conditional,
                    nextPlatforms, rangeLocked);
        }

        public RouteIntent withDatasetKey(String nextDatasetKey) {
            return new RouteIntent(question, task, sku, category, nextDatasetKey, startDate, endDate, conditional,
                    platforms, rangeLocked);
        }
    }

    /** G2 产物：不可变范围 + 冻结的 QueryContext。context 为 null 表示该范围不需要商品级取数。 */
    public record PinnedRoute(String requestId, RouteIntent intent, List<String> skus, QueryContext context,
                              String fingerprint) {

        public PinnedRoute {
            skus = skus == null ? List.of() : List.copyOf(skus);
            fingerprint = fingerprint == null ? "" : fingerprint;
        }

        public boolean pinnedContext() {
            return context != null;
        }

        public String datasetKey() {
            return context != null ? context.scope().datasetKey()
                    : (intent == null ? null : intent.datasetKey());
        }

        public String metricContractVersion() {
            return context == null ? null : context.metricContractVersion();
        }

        public String policyVersion() {
            return context == null ? null : context.policyVersion();
        }

        public LocalDate startDate() {
            return intent == null ? null : intent.startDate();
        }

        public LocalDate endDate() {
            return intent == null ? null : intent.endDate();
        }
    }

    /** G2 拒绝：clarification=true 表示「缺参数/候选不唯一」，本轮以候选结束；否则是硬拒绝（403/404）。 */
    public record Rejection(String code, String message, List<String> candidates, boolean clarification) {

        public Rejection {
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
        }

        public static Rejection clarification(String code, String message, List<String> candidates) {
            return new Rejection(code, message, candidates, true);
        }

        public static Rejection refuse(String code, String message) {
            return new Rejection(code, message, List.of(), false);
        }
    }

    public record RouteGateResult(PinnedRoute route, Rejection rejection) {

        public static RouteGateResult ok(PinnedRoute route) {
            return new RouteGateResult(route, null);
        }

        public static RouteGateResult rejected(Rejection rejection) {
            return new RouteGateResult(null, rejection);
        }

        public boolean ok() {
            return route != null && rejection == null;
        }

        public boolean clarification() {
            return rejection != null && rejection.clarification();
        }
    }

    /**
     * 路由 Agent（LLM / 规则 / 结构化直通）产出的不可信候选，必须交由 G2（ProductService）审批冻结。
     */
    public record RouteProposal(Action action, String task, boolean conditional,
                                String candidateSku, String candidateCategory, String candidateKeyword,
                                LocalDate startDate, LocalDate endDate, Integer days,
                                List<String> missingFields, String clarificationQuestion, String source) {

        public enum Action {
            NEW_QUESTION, SUPPLEMENT, CANCEL, AMBIGUOUS
        }

        public RouteProposal {
            action = action == null ? Action.NEW_QUESTION : action;
            task = task == null || task.isBlank() ? "OVERVIEW" : task.trim();
            candidateSku = candidateSku == null || candidateSku.isBlank() ? null : candidateSku.trim();
            candidateCategory = candidateCategory == null || candidateCategory.isBlank()
                    ? null : candidateCategory.trim();
            candidateKeyword = candidateKeyword == null || candidateKeyword.isBlank()
                    ? null : candidateKeyword.trim();
            missingFields = missingFields == null ? List.of() : List.copyOf(missingFields);
            clarificationQuestion = clarificationQuestion == null || clarificationQuestion.isBlank()
                    ? null : clarificationQuestion.trim();
            source = source == null || source.isBlank() ? "RULE" : source.trim();
        }
    }

    /**
     * 既有问答引擎的入参：历史只作为摘要，工具数据必须本轮重新取。
     *
     * <p>{@code pinnedFrom/pinnedTo/pinnedPlatforms} 与 {@code pinnedRoute} 是 G2 冻结的范围。
     */
    public record EngineRequest(String requestId, String ownerHash, String sessionId, String question,
                                LocalDate businessDate, String contextJson, String history,
                                LocalDate pinnedFrom, LocalDate pinnedTo, List<String> pinnedPlatforms,
                                PinnedRoute pinnedRoute,
                                com.xiaomi.eagle.ai.v2.harness.RoutePlan routePlan) {

        public EngineRequest {
            pinnedPlatforms = pinnedPlatforms == null ? List.of() : List.copyOf(pinnedPlatforms);
        }

        /** 兼容 11 参构造：未显式传入 G2 签发的 RoutePlan。 */
        public EngineRequest(String requestId, String ownerHash, String sessionId, String question,
                             LocalDate businessDate, String contextJson, String history,
                             LocalDate pinnedFrom, LocalDate pinnedTo, List<String> pinnedPlatforms,
                             PinnedRoute pinnedRoute) {
            this(requestId, ownerHash, sessionId, question, businessDate, contextJson, history,
                    pinnedFrom, pinnedTo, pinnedPlatforms, pinnedRoute, null);
        }

        /** 兼容 10 参构造：未显式传入 PinnedRoute。 */
        public EngineRequest(String requestId, String ownerHash, String sessionId, String question,
                             LocalDate businessDate, String contextJson, String history,
                             LocalDate pinnedFrom, LocalDate pinnedTo, List<String> pinnedPlatforms) {
            this(requestId, ownerHash, sessionId, question, businessDate, contextJson, history,
                    pinnedFrom, pinnedTo, pinnedPlatforms, null, null);
        }

        /** 兼容旧构造：没有冻结范围（旧链路/测试）。 */
        public EngineRequest(String requestId, String ownerHash, String sessionId, String question,
                             LocalDate businessDate, String contextJson, String history) {
            this(requestId, ownerHash, sessionId, question, businessDate, contextJson, history,
                    null, null, List.of(), null, null);
        }

        public boolean pinned() {
            return pinnedFrom != null && pinnedTo != null;
        }
    }

    /**
     * 引擎返回：narrative 是模型正文，其余字段是 Java 可信数据（模型不能改写）。
     *
     * <p>{@code scopeFrom/scopeTo} 是引擎<b>实际查询</b>用的窗口（它自己声明）。G4 拿它和 G2 冻结的窗口比，
     * 不一致就把图表/证据判为不可信——「引擎说它查了同一范围」必须能被核对，不能默认相信。
     */
    public record EngineAnswer(NarrativeDraft narrative, String provider, String status,
                               Map<String, Object> answer, Set<String> taskIds, List<String> evidenceIds,
                               Map<String, Object> metrics, List<Map<String, Object>> chartSeries,
                               Set<String> allowedNumbers, List<ConditionalOutcome> conditionals,
                               List<String> missingData, String metricContractVersion, String resultVersion,
                               String fallbackReason, LocalDate scopeFrom, LocalDate scopeTo,
                               com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest pendingOnDemandReport) {

        public EngineAnswer {
            answer = answer == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(answer));
            taskIds = taskIds == null ? Set.of() : Set.copyOf(taskIds);
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
            metrics = metrics == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metrics));
            chartSeries = chartSeries == null ? List.of() : List.copyOf(chartSeries);
            allowedNumbers = allowedNumbers == null ? Set.of() : Set.copyOf(allowedNumbers);
            conditionals = conditionals == null ? List.of() : List.copyOf(conditionals);
            missingData = missingData == null ? List.of() : List.copyOf(missingData);
            narrative = narrative == null ? NarrativeDraft.of("", "unknown") : narrative;
        }

        /** 兼容 16 参构造：不含待 G4 验收的按需报告候选。 */
        public EngineAnswer(NarrativeDraft narrative, String provider, String status,
                            Map<String, Object> answer, Set<String> taskIds, List<String> evidenceIds,
                            Map<String, Object> metrics, List<Map<String, Object>> chartSeries,
                            Set<String> allowedNumbers, List<ConditionalOutcome> conditionals,
                            List<String> missingData, String metricContractVersion, String resultVersion,
                            String fallbackReason, LocalDate scopeFrom, LocalDate scopeTo) {
            this(narrative, provider, status, answer, taskIds, evidenceIds, metrics, chartSeries,
                    allowedNumbers, conditionals, missingData, metricContractVersion, resultVersion,
                    fallbackReason, scopeFrom, scopeTo, null);
        }

        /** 兼容旧构造：未声明查询窗口 = 无法证明与冻结范围一致。 */
        public EngineAnswer(NarrativeDraft narrative, String provider, String status,
                            Map<String, Object> answer, Set<String> taskIds, List<String> evidenceIds,
                            Map<String, Object> metrics, List<Map<String, Object>> chartSeries,
                            Set<String> allowedNumbers, List<ConditionalOutcome> conditionals,
                            List<String> missingData, String metricContractVersion, String resultVersion,
                            String fallbackReason) {
            this(narrative, provider, status, answer, taskIds, evidenceIds, metrics, chartSeries,
                    allowedNumbers, conditionals, missingData, metricContractVersion, resultVersion,
                    fallbackReason, null, null, null);
        }

        /** 换掉「引擎原始回答体」：旧正文/旧图表/旧证据要按可信口径重建时用。 */
        public EngineAnswer withAnswer(Map<String, Object> next) {
            return new EngineAnswer(narrative, provider, status, next, taskIds, evidenceIds, metrics,
                    chartSeries, allowedNumbers, conditionals, missingData, metricContractVersion,
                    resultVersion, fallbackReason, scopeFrom, scopeTo, pendingOnDemandReport);
        }

        public EngineAnswer withNarrative(NarrativeDraft next) {
            return new EngineAnswer(next, provider, status, answer, taskIds, evidenceIds, metrics, chartSeries,
                    allowedNumbers, conditionals, missingData, metricContractVersion, resultVersion,
                    fallbackReason, scopeFrom, scopeTo, pendingOnDemandReport);
        }

        public EngineAnswer withPendingOnDemandReport(
                com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest pending) {
            return new EngineAnswer(narrative, provider, status, answer, taskIds, evidenceIds, metrics, chartSeries,
                    allowedNumbers, conditionals, missingData, metricContractVersion, resultVersion,
                    fallbackReason, scopeFrom, scopeTo, pending);
        }
    }

    /** 模型正文 + 它声明的引用数字/任务/条件结论；任何一项都要过 G4。 */
    public record NarrativeDraft(String text, String conclusion, String provider, Set<String> citedNumbers,
                                 Set<String> taskIds, String conditionClaim, List<String> actions) {

        public NarrativeDraft {
            text = text == null ? "" : text;
            conclusion = conclusion == null ? "" : conclusion;
            provider = provider == null ? "unknown" : provider;
            citedNumbers = citedNumbers == null ? Set.of() : Set.copyOf(citedNumbers);
            taskIds = taskIds == null ? Set.of() : Set.copyOf(taskIds);
            actions = actions == null ? List.of() : List.copyOf(actions);
        }

        public static NarrativeDraft of(String text, String provider) {
            return new NarrativeDraft(text, "", provider, Set.of(), Set.of(), null, List.of());
        }

        public boolean blank() {
            return text.isBlank() && conclusion.isBlank();
        }
    }

    /**
     * G3/G4 共用事实：allowedNumbers 是唯一允许出现在正文里的数字集合。
     *
     * @param metricOverrides 契约覆盖旧引擎指标的追溯清单（field/legacyValue/contractValue/action）：
     *                        同名指标只要旧引擎与契约不一致就以契约为准，并在这里留痕
     */
    public record TrustedFacts(PinnedRoute route, Map<String, Object> metrics,
                               List<Map<String, Object>> chartSeries, List<String> evidenceIds,
                               Set<String> taskIds, Set<String> allowedNumbers,
                               List<ConditionalOutcome> conditionals, List<String> missingData,
                               String metricContractVersion, String policyVersion, String resultVersion,
                               List<Map<String, Object>> metricOverrides) {

        public TrustedFacts {
            metrics = metrics == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metrics));
            chartSeries = chartSeries == null ? List.of() : List.copyOf(chartSeries);
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
            taskIds = taskIds == null ? Set.of() : Set.copyOf(taskIds);
            allowedNumbers = allowedNumbers == null ? Set.of() : Set.copyOf(allowedNumbers);
            conditionals = conditionals == null ? List.of() : List.copyOf(conditionals);
            missingData = missingData == null ? List.of() : List.copyOf(missingData);
            metricOverrides = metricOverrides == null ? List.of() : List.copyOf(metricOverrides);
        }

        public ConditionalOutcome conditional(String ruleId) {
            return conditionals.stream().filter(c -> c.ruleId().equals(ruleId)).findFirst().orElse(null);
        }
    }

    /** 条件规则（T002）三态：执行过 / 未触发 / 无法判定。 */
    public record ConditionalOutcome(String ruleId, String verdict, String reason, String policyVersion,
                                     List<String> details) {

        public static final String RULE_T002 = "T002";
        public static final String TRIGGERED = "TRIGGERED";
        public static final String NOT_TRIGGERED = "NOT_TRIGGERED";
        public static final String UNDETERMINED = "UNDETERMINED";

        public ConditionalOutcome {
            details = details == null ? List.of() : List.copyOf(details);
        }

        public static ConditionalOutcome triggered(String ruleId, String reason) {
            return new ConditionalOutcome(ruleId, TRIGGERED, reason, null, List.of());
        }

        public static ConditionalOutcome notTriggered(String ruleId, String reason) {
            return new ConditionalOutcome(ruleId, NOT_TRIGGERED, reason, null, List.of());
        }

        public static ConditionalOutcome undetermined(String ruleId, String reason) {
            return new ConditionalOutcome(ruleId, UNDETERMINED, reason, null, List.of());
        }
    }

    /** 工具尝试记录：参数错误、失败、被预算拒绝都记，避免「看起来只调了 1 次」。 */
    public record ToolAttempt(String tool, boolean ok, String errorCode, String dataView, long atMillis) {
    }

    /** G4 结论：checks 是逐项通过情况，missingItems 是可展示给用户的缺项原因。 */
    public record GateReport(boolean passed, List<String> missingItems, List<String> checks) {

        public GateReport {
            missingItems = missingItems == null ? List.of() : List.copyOf(missingItems);
            checks = checks == null ? List.of() : List.copyOf(checks);
        }

        public static GateReport pass(List<String> checks) {
            return new GateReport(true, List.of(), checks);
        }

        public static GateReport fail(List<String> missingItems, List<String> checks) {
            return new GateReport(false, missingItems, checks);
        }
    }

    /**
     * 待补参草案：只存业务信息（任务/范围/候选/追问次数），不存提示词与模型推理。
     * draftId + version 是不可变凭据，领取必须原子且只能成功一次。
     */
    public record ClarificationDraft(String draftId, String sessionId, long version, String question,
                                     RouteIntent intent, List<String> missingFields, List<String> candidates,
                                     int followUps, Instant createdAt, Instant expiresAt) {

        public ClarificationDraft {
            missingFields = missingFields == null ? List.of() : List.copyOf(missingFields);
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
        }

        public boolean expired(Instant now) {
            return expiresAt != null && now != null && !now.isBefore(expiresAt);
        }

        public ClarificationDraft claimedCopy() {
            return new ClarificationDraft(draftId, sessionId, version, question, intent, missingFields,
                    candidates, followUps + 1, createdAt, expiresAt);
        }
    }

    /** 草案领取结果；degraded=true 表示主存储不可用、已回落 MySQL，响应里必须能解释。 */
    public record DraftClaim(Status status, ClarificationDraft draft, boolean degraded) {

        public enum Status {
            CLAIMED, MISSING, EXPIRED, VERSION_MISMATCH
        }

        public static DraftClaim claimed(ClarificationDraft draft, boolean degraded) {
            return new DraftClaim(Status.CLAIMED, draft, degraded);
        }

        public static DraftClaim of(Status status, ClarificationDraft draft, boolean degraded) {
            return new DraftClaim(status, draft, degraded);
        }

        public boolean claimed() {
            return status == Status.CLAIMED;
        }
    }

    /** 事件视图：seq 由事件日志唯一分配，SSE 客户端按 seq 去重。 */
    public record EventView(long seq, String event, String requestId, String sessionId,
                            Map<String, Object> data, long timestamp) {

        public EventView {
            data = data == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(data));
        }

        public boolean terminal() {
            return "completed".equals(event) || "failed".equals(event) || "cancelled".equals(event);
        }
    }

    /**
     * 持久状态 + 消息：GET /api/ai/requests/{id} 的唯一响应体。
     *
     * <p>{@code scope} 是<b>后端确认过的</b>范围（数据集 / sku 集合 / 平台 / 自然日窗口 / 时区），
     * 与前端提交前展示的筛选条件区分开：前端把它显示成「已确认范围」，
     * 用户才能看出「我选的」和「真正查的」是不是一回事。
     */
    public record RequestView(String requestId, String sessionId, String state, String locale, String question,
                              String errorCode, String reason, String snapshotVersion,
                              Map<String, Object> answer, int modelCalls, int toolCalls, int attempts,
                              Instant createdAt, Instant startedAt, Instant finishedAt,
                              Map<String, Object> scope) {

        public RequestView {
            answer = answer == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(answer));
            scope = scope == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(scope));
        }

        /** 兼容旧构造：没有范围回执。 */
        public RequestView(String requestId, String sessionId, String state, String locale, String question,
                           String errorCode, String reason, String snapshotVersion,
                           Map<String, Object> answer, int modelCalls, int toolCalls, int attempts,
                           Instant createdAt, Instant startedAt, Instant finishedAt) {
            this(requestId, sessionId, state, locale, question, errorCode, reason, snapshotVersion, answer,
                    modelCalls, toolCalls, attempts, createdAt, startedAt, finishedAt, Map.of());
        }

        public boolean terminal() {
            return AiRequestStatus.isTerminal(state);
        }
    }

    /** 进程重启恢复结果：RUNNING 无法安全恢复必须显式失败，PENDING 重新排队。 */
    public record RecoveryReport(int interrupted, int reclaimed) {
    }

    /** 兼容旧 SSE 的负载构造辅助：事件名与 data 分离，data 里再放一份 event 供前端兜底。 */
    public static Map<String, Object> eventPayload(String event, Map<String, Object> payload) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (payload != null) {
            data.putAll(payload);
        }
        data.remove("event");
        data.remove("seq");
        data.put("event", event);
        return data;
    }

    /** 只读的候选列表，用于回答体（前端据此渲染按钮）。 */
    public static List<String> distinct(List<String> values) {
        List<String> out = new ArrayList<>();
        for (String value : values) {
            if (value != null && !value.isBlank() && !out.contains(value)) {
                out.add(value);
            }
        }
        return out;
    }
}
