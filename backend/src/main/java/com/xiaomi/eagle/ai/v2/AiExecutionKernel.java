package com.xiaomi.eagle.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * V2 执行内核：G2 固定范围 → G3 单轮执行 → G4 五道校验 → 持久化 → 终态事件。
 *
 * <p>执行顺序固定，任何一步失败都不能「先发成功再补写库」：
 * <ol>
 *   <li>G2：授权 + sku 解析 + QueryContext 冻结；缺参直接以候选收尾（不调模型、不调工具）；</li>
 *   <li>G3：单次引擎调用，预算/取消/deadline 在 {@link AiExecutionState} 里原子预占；</li>
 *   <li>G4：结构 → 覆盖 → 口径 → 证据 → 条件结论；失败先用统计结果确定性纠正一次；</li>
 *   <li>写 ASSISTANT 消息与运行记录成功后，才追加 completed 事件。</li>
 * </ol>
 *
 * <p>取消与成功竞态：store 的条件迁移是唯一裁判。取消先到 → sink.complete 返回 false，
 * 不再发 completed；成功先到 → 取消接口看到终态直接返回现状。
 */
@Slf4j
public class AiExecutionKernel {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private static final long DEFAULT_MODEL_BUDGET_MS = 45_000L;
    private static final long DEFAULT_REQUEST_BUDGET_MS = 55_000L;
    private static final int DEFAULT_MAX_TOOLS = 6;
    private static final int DEFAULT_MAX_MODELS = 12;

    private final AiRequestStore store;
    private final AiEventJournal journal;
    private final AiResultSink sink;
    private final AiAnswerEngine engine;
    private final AiFactsAssembler factsAssembler;
    private final RouteScopeGate routeGate;
    private final AnswerGate answerGate;
    private final AiRouteDraftStore drafts;
    private final AiConfigPinner pinner;
    private final AiActiveRunRegistry registry;
    private final Supplier<Instant> clock;
    private final Duration draftTtl;
    private final int maxCorrections;
    private final AiV2Router router;
    private final AiNarrativeCorrector corrector;
    private final int maxClarificationRounds;
    private volatile com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotStore snapshotStore;
    private volatile com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort onDemandReportPort;
    private volatile com.xiaomi.eagle.ai.v2.harness.LocalAnalyticsPort remoteAnalyticsPort;

    public AiExecutionKernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                             AiAnswerEngine engine, AiFactsAssembler factsAssembler, RouteScopeGate routeGate,
                             AnswerGate answerGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                             AiActiveRunRegistry registry, Supplier<Instant> clock) {
        this(store, journal, sink, engine, factsAssembler, routeGate, answerGate, drafts, pinner, registry,
                clock, Duration.ofMinutes(15), 1, null, null, 3);
    }

    public AiExecutionKernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                             AiAnswerEngine engine, AiFactsAssembler factsAssembler, RouteScopeGate routeGate,
                             AnswerGate answerGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                             AiActiveRunRegistry registry, Supplier<Instant> clock, Duration draftTtl,
                             int maxCorrections) {
        this(store, journal, sink, engine, factsAssembler, routeGate, answerGate, drafts, pinner, registry,
                clock, draftTtl, maxCorrections, null, null, 3);
    }

    public AiExecutionKernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                             AiAnswerEngine engine, AiFactsAssembler factsAssembler, RouteScopeGate routeGate,
                             AnswerGate answerGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                             AiActiveRunRegistry registry, Supplier<Instant> clock, Duration draftTtl,
                             int maxCorrections, AiV2Router router, AiNarrativeCorrector corrector,
                             int maxClarificationRounds) {
        this.store = store;
        this.journal = journal;
        this.sink = sink;
        this.engine = engine;
        this.factsAssembler = factsAssembler;
        this.routeGate = routeGate;
        this.answerGate = answerGate;
        this.drafts = drafts;
        this.pinner = pinner;
        this.registry = registry;
        this.clock = clock == null ? Instant::now : clock;
        this.draftTtl = draftTtl == null ? Duration.ofMinutes(15) : draftTtl;
        this.maxCorrections = Math.max(1, maxCorrections);
        this.router = router;
        this.corrector = corrector;
        this.maxClarificationRounds = Math.max(1, maxClarificationRounds);
    }

    /** 装配按需日报发布与 G4 后可信快照持久化所需的端口（不影响既有 11~16 参单测构造器）。 */
    public void configureHarnessPorts(com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotStore snapshotStore,
                                    com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort onDemandReportPort,
                                    com.xiaomi.eagle.ai.v2.harness.LocalAnalyticsPort remoteAnalyticsPort) {
        this.snapshotStore = snapshotStore;
        this.onDemandReportPort = onDemandReportPort;
        this.remoteAnalyticsPort = remoteAnalyticsPort;
    }

    /** 兼容单测/旧调用：无租约约束地执行一条已领取的 RUNNING 记录。 */
    public void execute(String id) {
        execute(id, null, 0, () -> true);
    }

    /**
     * 只在仍由本 worker/代次持有的 RUNNING 状态执行；PENDING 必须先由执行器原子领取。
     * workerId 为空时按兼容路径执行（不校验租约），仅用于离线单测。
     */
    public void execute(String id, String workerId, int generation, BooleanSupplier leaseValid) {
        AiRequestRecord record = store.findById(id).orElse(null);
        if (record == null || !AiRequestStatus.RUNNING.name().equals(record.getStatus())) {
            return;
        }
        if (workerId != null && (!workerId.equals(record.getWorkerId()) || record.getAttempts() != generation)) {
            log.warn("ai.v2 execute skipped stale worker requestId={} worker={} generation={} actualWorker={} actualGeneration={}",
                    record.getRequestId(), workerId, generation, record.getWorkerId(), record.getAttempts());
            return;
        }
        if (workerId != null && record.getLeaseExpiresAt() != null
                && !record.getLeaseExpiresAt().isAfter(Instant.now())) {
            log.warn("ai.v2 execute skipped expired lease requestId={} worker={} lease={}",
                    record.getRequestId(), workerId, record.getLeaseExpiresAt());
            return;
        }
        AiConfigSnapshot snapshot = pinner == null ? null : pinner.resolve(record.getSnapshotVersion());
        AiRuntimeSettings runtime = snapshot == null ? null : snapshot.runtimeSettings();
        long modelBudget = runtime == null ? DEFAULT_MODEL_BUDGET_MS : runtime.modelBudgetMs();
        long requestBudget = runtime == null ? DEFAULT_REQUEST_BUDGET_MS : runtime.requestTimeoutMs();
        int maxTools = runtime == null ? DEFAULT_MAX_TOOLS : runtime.maxToolCalls();
        int maxModels = runtime == null ? DEFAULT_MAX_MODELS : runtime.maxModelCalls();

        AiRunContext context = new AiRunContext(record.getRequestId(), record.getOwnerHash(),
                record.getSessionId(),
                record.getStartedAt() == null ? System.currentTimeMillis() : record.getStartedAt().toEpochMilli(),
                modelBudget, requestBudget, maxTools, maxModels,
                data -> publish(record, data), snapshot);
        AiExecutionState state = new AiExecutionState(context);
        state.bindLease(workerId, generation);
        context.leaseValidator(leaseValid);
        if (registry != null) {
            registry.register(record.getOwnerHash(), record.getRequestId(), record.getSessionId(), context);
        }
        try {
            sink.appendUserMessage(record, snapshot);
            context.emit("started", startedPayload(record, snapshot, state));
            runWork(record, context, state);
        } catch (RuntimeException e) {
            if (context.cancelled()) {
                finishCancelled(record, context, state, context.cancelReason());
            } else {
                log.warn("ai.v2 failed requestId={} type={} msg={}", record.getRequestId(),
                        e.getClass().getSimpleName(), e.getMessage(), e);
                finishFailed(record, context, state, codeOf(e), messageOf(e));
            }
        } finally {
            if (registry != null) {
                registry.remove(record.getOwnerHash(), record.getRequestId());
            }
        }
    }

    // ------------------------------------------------------------------ 主管线

    private void runWork(AiRequestRecord record, AiRunContext context, AiExecutionState state) {
        AiV2Models.RouteIntent intent = RouteHints.decode(record.getRouteHintJson(), record);
        String history = sink.history(record, context.runtime());
        int followUps = 0;

        if (router != null) {
            AiV2Models.ClarificationDraft pending = record.getDraftId() == null
                    ? drafts.peek(record.getSessionId(), clock.get()).orElse(null) : null;
            context.emit("route_started", Map.of(
                    "question", record.getQuestion(),
                    "hasPendingDraft", pending != null));
            AiV2Models.RouteProposal proposal = router.route(record.getQuestion(), history,
                    intent, pending, context, state);
            if (context.cancelled()) {
                finishCancelled(record, context, state, context.cancelReason());
                return;
            }
            if (proposal != null) {
                if (proposal.action() == AiV2Models.RouteProposal.Action.CANCEL) {
                    drafts.discard(record.getSessionId());
                    finishRouteMessage(record, context, state, "已取消本次待补充查询。", "ROUTE_CANCELLED");
                    return;
                }
                if (proposal.action() == AiV2Models.RouteProposal.Action.SUPPLEMENT && pending != null) {
                    AiV2Models.DraftClaim claim = drafts.claim(record.getSessionId(),
                            pending.draftId(), pending.version(), clock.get());
                    if (!claim.claimed()) {
                        finishClarification(record, context, state, intent,
                                AiV2Models.Rejection.clarification("DRAFT_RECONFIRM",
                                        "上一轮待补充查询已过期或已更新，请重新确认查询范围",
                                        pending.candidates()), 0);
                        return;
                    }
                    followUps = claim.draft().followUps();
                    intent = mergeProposalWithDraft(intent, claim.draft(), proposal);
                } else {
                    if (pending != null) {
                        drafts.discard(record.getSessionId());
                    }
                    intent = mergeProposal(intent, proposal);
                    if (proposal.action() == AiV2Models.RouteProposal.Action.AMBIGUOUS
                            && proposal.clarificationQuestion() != null) {
                        finishClarification(record, context, state, intent,
                                AiV2Models.Rejection.clarification("ROUTE_AMBIGUOUS",
                                        proposal.clarificationQuestion(), List.of()), followUps);
                        return;
                    }
                }
            }
        }

        // ① G2 核定本轮数据集、商品和日期，范围未确定时返回补参。
        AiV2Models.RouteGateResult gate = routeGate.pin(intent, record.getRequestId());
        if (!gate.ok()) {
            if (gate.clarification()) {
                if (followUps >= maxClarificationRounds) {
                    drafts.discard(record.getSessionId());
                    finishFailed(record, context, state, "CLARIFICATION_LIMIT_EXCEEDED",
                            "补参追问已达上限（" + maxClarificationRounds + " 次），请直接提供完整商品与日期范围后重试");
                    return;
                }
                finishClarification(record, context, state, intent, gate.rejection(), followUps);
            } else {
                finishFailed(record, context, state, gate.rejection().code(), gate.rejection().message());
            }
            return;
        }
        AiV2Models.PinnedRoute route = gate.route();
        context.pinDatasetKey(route.datasetKey());
        context.pinWindow(route.startDate(), route.endDate());
        com.xiaomi.eagle.ai.v2.harness.RoutePlan approvedPlan = null;
        if (route.pinnedContext()) {
            boolean reportIntent = com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner.isReportIntent(record.getQuestion());
            com.xiaomi.eagle.ai.v2.harness.ExecutionBudget sharedBudget =
                    new com.xiaomi.eagle.ai.v2.harness.ExecutionBudget(context, 2, 3);
            approvedPlan = routeGate.approvePlan(route, sharedBudget, reportIntent);
            state.pinRoutePlan(approvedPlan);
        }
        context.emit("route_resolved", routePayload(route, approvedPlan));

        if (!state.usable()) {
            finishCancelled(record, context, state, state.blockReason());
            return;
        }

        // ② 引擎按 G2 执行计划分流，所有业务工具都经过 G3。
        AiV2Models.EngineRequest request = new AiV2Models.EngineRequest(record.getRequestId(),
                record.getOwnerHash(), record.getSessionId(), record.getQuestion(),
                parseDate(record.getBusinessDate()), record.getContextJson(), history,
                route.startDate(), route.endDate(),
                route.intent() == null ? List.of() : route.intent().platforms(), route, approvedPlan);
        AiV2Models.EngineAnswer answer = engine.answer(request, context, state);

        if (context.cancelled()) {
            finishCancelled(record, context, state, context.cancelReason());
            return;
        }
        if (context.requestRemainingMillis() <= 0) {
            finishFailed(record, context, state, "DEADLINE_EXCEEDED", "执行超过本次请求预算");
            return;
        }
        if (answer == null) {
            finishFailed(record, context, state, "EMPTY_ANSWER", "问答引擎未返回结果");
            return;
        }
        if ("FAILED".equalsIgnoreCase(answer.status()) || "ANALYTICS_QUERY_FAILED".equals(answer.fallbackReason())) {
            finishFailed(record, context, state,
                    answer.fallbackReason() != null && !answer.fallbackReason().isBlank()
                            ? answer.fallbackReason() : "ANALYTICS_QUERY_FAILED",
                    textOf(answer));
            return;
        }

        AiV2Models.TrustedFacts facts = factsAssembler.assemble(route, answer, state, context);
        boolean deterministicT1 = approvedPlan != null
                && approvedPlan.mode() == com.xiaomi.eagle.ai.v2.harness.ExecutionMode.T1_DIRECT;
        if (deterministicT1) {
            // ④ T1 正文由 Java 用可信字段组装：带分子/分母；数据不可用时明确说明缺什么，不写 0 冒充。
            AiV2Models.NarrativeDraft t1 = t1Narrative(route, facts);
            Map<String, Object> answerBody = new LinkedHashMap<>(answer.answer());
            answerBody.put("answerText", t1.text());
            answerBody.put("conclusion", t1.conclusion());
            answer = answer.withNarrative(t1).withAnswer(answerBody);
        }
        if (facts.missingData().contains(AnswerGate.ENGINE_SCOPE_STALE)) {
            // 旧引擎的正文、图表、证据出自别的范围/版本：整段丢掉，只交付 L6 能证明的字段。
            // 保留旧正文会同时出现「8 条」和「0 条评论」两种说法。
            AiV2Models.NarrativeDraft rebuilt = AnswerGate.rebuild(facts);
            answer = answer.withNarrative(rebuilt).withAnswer(l6OnlyAnswer(facts, rebuilt));
        }
        // ③ G4 对照可信指标和证据验收正文，失败时进入修正或降级。
        AiV2Models.GateReport report = answerGate.check(route, facts, answer.narrative());
        boolean corrected = false;
        for (int i = 0; i < maxCorrections && !report.passed(); i++) {
            AiV2Models.NarrativeDraft fixed = null;
            // ⑤ 确定性 T1 不调用模型改写：数据不可用时直接确定性降级，模型调用保持 0。
            if (!deterministicT1 && corrector != null) {
                fixed = corrector.correct(route, facts, answer.narrative(), report, context, state)
                        .orElse(null);
            }
            if (fixed != null) {
                AiV2Models.GateReport modelReport = answerGate.check(route, facts, fixed);
                if (modelReport.passed()) {
                    answer = answer.withNarrative(fixed);
                    report = modelReport;
                    corrected = true;
                    break;
                }
                answer = answer.withNarrative(fixed);
                report = modelReport;
            }
            AiV2Models.NarrativeDraft deterministic = answerGate.correct(facts, answer.narrative());
            answer = answer.withNarrative(deterministic);
            report = answerGate.check(route, facts, deterministic);
            corrected = true;
        }
        boolean degraded = !report.passed();
        if (degraded) {
            context.emit("gate_failed", gatePayload(report, corrected));
        }

        Map<String, Object> generatedReportMeta = null;
        if (answer.pendingOnDemandReport() != null) {
            if (degraded) {
                log.warn("ai.v2 on-demand report blocked by G4 requestId={} missing={}",
                        record.getRequestId(), report.missingItems());
                List<String> nextMissing = new ArrayList<>(report.missingItems());
                nextMissing.add("ON_DEMAND_REPORT_G4_REJECTED");
                report = new AiV2Models.GateReport(false, nextMissing, report.checks());
            } else {
                if (context.cancelled()) {
                    finishCancelled(record, context, state, context.cancelReason());
                    return;
                }
                if (context.requestRemainingMillis() <= 0) {
                    finishFailed(record, context, state, "DEADLINE_EXCEEDED", "按需报告写库前超出请求预算");
                    return;
                }
                if (!context.leaseValid()) {
                    // 租约已失效：不得再发起正式报告写入；报告幂等键保持不变，恢复后由新执行者重试。
                    log.warn("ai.v2 on-demand report skipped: lease lost requestId={}", record.getRequestId());
                    handleLostTerminal(record, state);
                    return;
                }
                try {
                    generatedReportMeta = commitOnDemandReportAfterG4(
                            record, route, answer, facts, context, state);
                } catch (com.xiaomi.eagle.common.BusinessException authEx) {
                    finishFailed(record, context, state,
                            authEx.getCode() == 403 ? "SCOPE_FORBIDDEN" : "AI_" + authEx.getCode(),
                            authEx.getMessage());
                    return;
                } catch (RuntimeException writeEx) {
                    String msg = writeEx.getMessage();
                    if (msg != null && msg.contains("403")) {
                        finishFailed(record, context, state, "SCOPE_FORBIDDEN", msg);
                        return;
                    }
                    if (msg != null && msg.contains("SNAPSHOT_FREEZE")) {
                        finishFailed(record, context, state, "SNAPSHOT_FREEZE_FAILED", msg);
                        return;
                    }
                    if (msg != null && msg.contains("WRITE_NOT_AUTHORIZED")) {
                        finishFailed(record, context, state, "WRITE_NOT_AUTHORIZED", msg);
                        return;
                    }
                    finishFailed(record, context, state, "REPORT_SAVE_FAILED", msg);
                    return;
                }
                if (generatedReportMeta != null && !generatedReportMeta.isEmpty()) {
                    String msg = "已通过 G4 验收并保存正式日报（版本 #" + generatedReportMeta.get("versionId")
                            + "，模式 " + generatedReportMeta.get("mode") + "），可前往报告中心查看。";
                    Map<String, Object> updatedAnswer = new LinkedHashMap<>(answer.answer());
                    updatedAnswer.put("answerText", msg);
                    updatedAnswer.put("conclusion", answer.narrative().conclusion());
                    updatedAnswer.put("generatedReport", generatedReportMeta);
                    answer = answer.withAnswer(updatedAnswer);
                }
            }
        } else if (!degraded && snapshotStore != null && route.pinnedContext() && state.hasAnyTrustedFact()) {
            // 租约失效后不再写可信快照；终态提交条件会兜底阻止旧执行者发成功事件。
            if (context.leaseValid()) {
                snapshotStore.saveVerified(record, route, state, null,
                        answer.narrative().conclusion(), facts, null);
            }
        }

        // ④ 先持久化终态，再发送 SSE 完成事件，支持断线后查询结果。
        Map<String, Object> payload = successPayload(record, answer, facts, report, corrected, degraded,
                context, state);
        // ④ 先以 worker/代次条件提交数据库终态；只有提交成功的执行者才能写会话与发 completed。
        boolean finished = commitTerminal(record, state, AiRequestStatus.SUCCEEDED.name(), null, null,
                writeJson(payload), context.modelCalls(), context.toolCalls(), clock.get());
        if (!finished) {
            handleLostTerminal(record, state);
            return;
        }
        boolean written = sink.complete(record, payload, textOf(answer), extraOf(answer, context, state));
        if (!written) {
            log.warn("ai.v2 terminal committed but conversation sink rejected requestId={}", record.getRequestId());
        }
        journal.appendTerminal(record.getId(), record.getSessionId(), "completed",
                completedPayload(payload, context, state));
    }

    // ------------------------------------------------------------------ 终态

    /** 缺参/候选不唯一：本轮以「需要补充参数」结束，不消耗模型与工具预算。 */
    private void finishClarification(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                                     AiV2Models.RouteIntent intent, AiV2Models.Rejection rejection,
                                     int currentFollowUps) {
        Instant now = clock.get();
        AiV2Models.ClarificationDraft saved = drafts.save(new AiV2Models.ClarificationDraft(
                UUID.randomUUID().toString(), record.getSessionId(), 1L, record.getQuestion(), intent,
                List.of(rejection.code()), rejection.candidates(), currentFollowUps + 1, now, now.plus(draftTtl)));

        Map<String, Object> clarification = new LinkedHashMap<>();
        clarification.put("draftId", saved.draftId());
        clarification.put("version", saved.version());
        clarification.put("expiresAt", saved.expiresAt() == null ? null : saved.expiresAt().toString());
        clarification.put("missingFields", saved.missingFields());
        clarification.put("candidates", saved.candidates());
        clarification.put("message", rejection.message());

        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("status", "NEEDS_CLARIFICATION");
        answer.put("answerText", rejection.message());
        answer.put("conclusion", rejection.message());
        answer.put("candidates", saved.candidates());
        answer.put("clarification", clarification);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", record.getRequestId());
        payload.put("sessionId", record.getSessionId());
        payload.put("answer", answer);
        payload.put("clarification", clarification);
        payload.put("provider", "java-g2");
        payload.put("fallbackReason", "CLARIFICATION");
        payload.put("status", "NEEDS_CLARIFICATION");
        payload.put("modelCalls", 0);
        payload.put("toolCalls", 0);
        payload.put("configVersion", record.getSnapshotVersion());

        boolean finished = commitTerminal(record, state, AiRequestStatus.SUCCEEDED.name(), null,
                "NEEDS_CLARIFICATION", writeJson(payload), 0, 0, clock.get());
        if (!finished) {
            handleLostTerminal(record, state);
            return;
        }
        boolean written = sink.complete(record, payload, rejection.message(), extraOf(null, context, state));
        if (!written) {
            log.warn("ai.v2 clarification committed but conversation sink rejected requestId={}",
                    record.getRequestId());
        }
        context.emit("clarification_required", clarification);
        journal.appendTerminal(record.getId(), record.getSessionId(), "completed",
                completedPayload(payload, context, state));
    }

    private void finishRouteMessage(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                                    String messageText, String reasonCode) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("status", "OK");
        answer.put("answerText", messageText);
        answer.put("conclusion", messageText);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", record.getRequestId());
        payload.put("sessionId", record.getSessionId());
        payload.put("answer", answer);
        payload.put("provider", "v2-router");
        payload.put("status", "OK");
        payload.put("modelCalls", context.modelCalls());
        payload.put("toolCalls", context.toolCalls());
        payload.put("configVersion", record.getSnapshotVersion());

        boolean finished = commitTerminal(record, state, AiRequestStatus.SUCCEEDED.name(), null,
                reasonCode, writeJson(payload), context.modelCalls(), context.toolCalls(), clock.get());
        if (!finished) {
            handleLostTerminal(record, state);
            return;
        }
        sink.complete(record, payload, messageText, extraOf(null, context, state));
        journal.appendTerminal(record.getId(), record.getSessionId(), "completed",
                completedPayload(payload, context, state));
    }

    private AiV2Models.RouteIntent mergeProposal(AiV2Models.RouteIntent base, AiV2Models.RouteProposal proposal) {
        String task = (base.task() == null || "OVERVIEW".equalsIgnoreCase(base.task()))
                && proposal.task() != null ? proposal.task() : base.task();
        String sku = base.sku() != null ? base.sku() : proposal.candidateSku();
        String category = base.category() != null ? base.category() : proposal.candidateCategory();
        java.time.LocalDate start = base.startDate();
        java.time.LocalDate end = base.endDate();
        if (!base.rangeLocked() && start == null && end == null) {
            if (proposal.startDate() != null && proposal.endDate() != null) {
                start = proposal.startDate();
                end = proposal.endDate();
            } else if (proposal.days() != null && proposal.days() > 0) {
                java.time.LocalDate today = java.time.LocalDate.now(com.xiaomi.eagle.query.QueryContext.ZONE);
                end = today.minusDays(1);
                start = end.minusDays(proposal.days() - 1L);
            }
        }
        return new AiV2Models.RouteIntent(base.question(), task, sku, category, base.datasetKey(),
                start, end, base.conditional() || proposal.conditional(), base.platforms(), base.rangeLocked());
    }

    private AiV2Models.RouteIntent mergeProposalWithDraft(AiV2Models.RouteIntent base,
                                                          AiV2Models.ClarificationDraft draft,
                                                          AiV2Models.RouteProposal proposal) {
        AiV2Models.RouteIntent prev = draft.intent();
        String sku = base.sku();
        if (sku == null) {
            sku = RouteScopeGate.candidateIn(base.question(), draft.candidates());
        }
        if (sku == null) {
            sku = proposal.candidateSku();
        }
        if (sku == null && prev != null) {
            sku = prev.sku();
        }
        String task = prev != null && prev.task() != null && !"OVERVIEW".equalsIgnoreCase(prev.task())
                ? prev.task() : proposal.task();
        String category = proposal.candidateCategory() != null
                ? proposal.candidateCategory() : (prev == null ? base.category() : prev.category());
        String datasetKey = base.datasetKey() != null
                ? base.datasetKey() : (prev == null ? null : prev.datasetKey());
        java.time.LocalDate start = base.startDate() != null ? base.startDate()
                : (proposal.startDate() != null ? proposal.startDate() : (prev == null ? null : prev.startDate()));
        java.time.LocalDate end = base.endDate() != null ? base.endDate()
                : (proposal.endDate() != null ? proposal.endDate() : (prev == null ? null : prev.endDate()));
        List<String> platforms = base.platforms() != null && !base.platforms().isEmpty()
                ? base.platforms() : (prev == null ? List.of() : prev.platforms());
        boolean conditional = base.conditional() || proposal.conditional() || (prev != null && prev.conditional());
        boolean rangeLocked = base.rangeLocked() || (prev != null && prev.rangeLocked());
        return new AiV2Models.RouteIntent(base.question(), task, sku, category, datasetKey,
                start, end, conditional, platforms, rangeLocked);
    }

    /**
     * 终态提交：绑定租约时按 worker/代次条件写；兼容路径退回旧的无条件 finish。
     * 返回 false 表示已失去执行权（被取消、被接管或租约过期），调用方不得写会话/发事件。
     */
    private boolean commitTerminal(AiRequestRecord record, AiExecutionState state, String status,
                                   String errorCode, String reason, String answerJson,
                                   Integer modelCalls, Integer toolCalls, Instant finishedAt) {
        String workerId = state == null ? null : state.workerId();
        if (workerId != null && !workerId.isBlank()) {
            return store.finishClaimed(record.getId(), workerId, state.generation(), status, errorCode,
                    reason, answerJson, modelCalls, toolCalls, finishedAt);
        }
        return store.finish(record.getId(), status, errorCode, reason, answerJson, modelCalls, toolCalls,
                finishedAt);
    }

    /** 终态提交失败：只记录，不再发第二个终态；取消由取消入口负责，租约过期由回收器负责。 */
    private void handleLostTerminal(AiRequestRecord record, AiExecutionState state) {
        AiRequestRecord current = store.findById(record.getId()).orElse(null);
        log.info("ai.v2 terminal not committed requestId={} expectedWorker={} currentStatus={} currentWorker={}",
                record.getRequestId(), state == null ? null : state.workerId(),
                current == null ? null : current.getStatus(),
                current == null ? null : current.getWorkerId());
    }

    /** T1 确定性正文：可核对时给出 N/T、N/C 的分子分母；不可用时不写 0，明确说明数据状态。 */
    private AiV2Models.NarrativeDraft t1Narrative(AiV2Models.PinnedRoute route,
                                                   AiV2Models.TrustedFacts facts) {
        Map<String, Object> metrics = facts == null ? Map.of() : facts.metrics();
        String range = route.startDate() + " ~ " + route.endDate();
        String skuText = route.skus() == null || route.skus().isEmpty()
                ? "全盘商品" : "商品 " + String.join(",", route.skus());
        Object total = metrics.get("T");
        Object negative = metrics.get("N");
        Object ratioNT = metrics.get("RATIO_N_T");
        Object ratioNC = metrics.get("RATIO_N_C");
        Object confirmed = metrics.get("C");
        if (total == null || "unknown".equals(String.valueOf(total))) {
            String reason = facts == null || facts.missingData().isEmpty()
                    ? "L6 指标不可用" : String.join("；", facts.missingData());
            String text = "范围 " + range + "（" + skuText + "）的 L6 指标不可用，"
                    + "无法给出可对账的分子/分母。原因：" + clipText(reason, 300);
            return new AiV2Models.NarrativeDraft(text, text, "harness-t1_direct",
                    Set.of(), Set.of("OVERVIEW"), null, List.of());
        }
        boolean demo = route.datasetKey() != null && route.datasetKey().endsWith(":demo");
        StringBuilder text = new StringBuilder(demo ? "演示评论数据：" : "")
                .append("范围 ").append(range).append("（").append(skuText)
                .append("）：评论总数 ").append(total).append(" 条，负面 ").append(negative).append(" 条");
        boolean zeroSample = "0".equals(String.valueOf(total)) || "0.0".equals(String.valueOf(total));
        if (ratioNT != null && !"unknown".equals(String.valueOf(ratioNT))) {
            text.append("；差评率 N/T = ").append(ratioNT).append("%（分母 T = ").append(total).append(" 条）");
        } else if (zeroSample) {
            text.append("；本期无样本，差评率 N/A（分母 T = 0）");
        } else {
            text.append("；差评率 N/A（分子/分母不可计算，不是 0%）");
        }
        if (ratioNC != null && !"unknown".equals(String.valueOf(ratioNC))) {
            text.append("；负面占已确认 N/C = ").append(ratioNC).append("%（分母 C = ")
                    .append(confirmed).append(" 条）");
        }
        text.append("。");
        if (facts != null && !facts.missingData().isEmpty()) {
            text.append(" 缺失项：").append(clipText(String.join("；", facts.missingData()), 240));
        }
        String body = text.toString();
        return new AiV2Models.NarrativeDraft(body, body, "harness-t1_direct",
                Set.of(), Set.of("OVERVIEW"), null, List.of());
    }

    private static String clipText(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private void finishFailed(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                              String code, String message) {
        String errorCode = code == null || code.isBlank() ? "AI_FAILED" : code;
        String errorMessage = message == null || message.isBlank() ? "问答执行失败" : message;
        boolean finished = commitTerminal(record, state, AiRequestStatus.FAILED.name(), errorCode, errorMessage,
                null, context.modelCalls(), context.toolCalls(), clock.get());
        if (!finished) {
            handleLostTerminal(record, state);
            return;
        }
        sink.finish(record, AiRequestStatus.FAILED.name(), errorCode, errorMessage);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", errorCode);
        payload.put("message", errorMessage);
        payload.put("retriable", !"INTERRUPTED".equals(errorCode));
        payload.put("modelCalls", context.modelCalls());
        payload.put("toolCalls", context.toolCalls());
        journal.appendTerminal(record.getId(), record.getSessionId(), "failed", payload);
    }

    private void finishCancelled(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                                 String reason) {
        String description = reason == null ? "已取消" : reason;
        boolean committed = commitTerminal(record, state, AiRequestStatus.CANCELLED.name(), "CANCELLED",
                description, null, context.modelCalls(), context.toolCalls(), clock.get());
        if (!committed) {
            // 取消/他人终态已经先提交：不覆盖，也不重复发事件。
            log.info("ai.v2 cancel terminal already committed requestId={}", record.getRequestId());
            return;
        }
        sink.finish(record, AiRequestStatus.CANCELLED.name(), "CANCELLED", description);
        journal.appendTerminal(record.getId(), record.getSessionId(), "cancelled",
                cancelledPayload("CANCELLED", description));
    }

    // ------------------------------------------------------------------ 事件与负载

    private void publish(AiRequestRecord record, Map<String, Object> data) {
        Object event = data.get("event");
        if (event == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>(data);
        payload.remove("event");
        payload.remove("seq");
        journal.append(record.getId(), record.getSessionId(), String.valueOf(event), payload);
    }

    private Map<String, Object> startedPayload(AiRequestRecord record, AiConfigSnapshot snapshot,
                                               AiExecutionState state) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("state", AiRequestStatus.RUNNING.name());
        payload.put("configVersion", record.getSnapshotVersion());
        payload.put("promptsSource", snapshot == null ? "LOCAL_FALLBACK" : snapshot.promptsSource());
        payload.put("provider", snapshot == null || snapshot.runtimeSettings() == null ? "unknown"
                : snapshot.runtimeSettings().provider());
        payload.put("maxToolCalls", state.maxToolCalls());
        payload.put("maxModelCalls", state.maxModelCalls());
        payload.put("requestBudgetMs", state.remainingMillis());
        return payload;
    }

    private Map<String, Object> routePayload(AiV2Models.PinnedRoute route) {
        return routePayload(route, null);
    }

    private Map<String, Object> routePayload(AiV2Models.PinnedRoute route,
                                             com.xiaomi.eagle.ai.v2.harness.RoutePlan plan) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("datasetKey", route.datasetKey());
        payload.put("skus", route.skus());
        payload.put("task", route.intent() == null ? null : route.intent().task());
        payload.put("startDate", route.startDate() == null ? null : route.startDate().toString());
        payload.put("endDate", route.endDate() == null ? null : route.endDate().toString());
        payload.put("platforms", route.intent() == null ? List.of() : route.intent().platforms());
        payload.put("timezone", com.xiaomi.eagle.query.QueryContext.ZONE.getId());
        payload.put("confirmed", true);
        payload.put("contextPinned", route.pinnedContext());
        payload.put("metricContractVersion", route.metricContractVersion());
        payload.put("policyVersion", route.policyVersion());
        payload.put("fingerprint", route.fingerprint());
        if (plan != null) {
            payload.put("planVersion", plan.planVersion());
            payload.put("executionMode", plan.mode().name());
            payload.put("allowedExperts", plan.allowedExperts().stream().map(Enum::name).toList());
            payload.put("allowedTools", plan.allowedTools());
            payload.put("writeAuthorized", plan.writeAuthorized());
            payload.put("onDemandReportIntent", plan.onDemandReportIntent());
        }
        return payload;
    }

    private Map<String, Object> successPayload(AiRequestRecord record, AiV2Models.EngineAnswer answer,
                                               AiV2Models.TrustedFacts facts, AiV2Models.GateReport report,
                                               boolean corrected, boolean degraded, AiRunContext context,
                                               AiExecutionState state) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", record.getRequestId());
        payload.put("sessionId", record.getSessionId());
        Map<String, Object> answerView = new LinkedHashMap<>(answer.answer());
        // 回答体里的 metrics 必须是权威值：真机事故就是 answer.metrics.totalComments=0
        // 与同一 SKU 的 L6 T=1 一起返回，前端读到哪个都能自相矛盾。
        if (facts != null && facts.metrics() != null && !facts.metrics().isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>();
            Object raw = answerView.get("metrics");
            if (raw instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> merged.put(String.valueOf(key), value));
            }
            merged.putAll(facts.metrics());
            answerView.put("metrics", merged);
        }
        if (state != null && state.approvedRoutePlan() != null) {
            answerView.putIfAbsent("planVersion", state.approvedRoutePlan().planVersion());
            answerView.putIfAbsent("executionMode", state.approvedRoutePlan().mode().name());
        }
        if (state != null && state.sourceDataVersion() != null) {
            answerView.putIfAbsent("dataVersion", state.sourceDataVersion());
        }
        // 部分完成与降级分开：PARTIAL 代表请求结束但交付项未全部满足，页面不能显示“已完成”。
        boolean partial = "PARTIAL".equalsIgnoreCase(answer.status());
        answerView.put("partial", partial);
        answerView.put("deliveryStatus", partial ? "PARTIAL" : (degraded ? "DEGRADED" : "COMPLETED"));
        payload.put("partial", partial);
        // 降级必须写在回答体里：前端只看 answer 也能看到「这份不是可信交付，缺什么」
        answerView.put("degraded", degraded);
        if (degraded) {
            answerView.put("missingItems", report == null ? List.of() : report.missingItems());
        }
        payload.put("answer", answerView);
        payload.put("provider", answer.provider());
        payload.put("fallbackReason", answer.fallbackReason());
        payload.put("status", answer.status());
        payload.put("modelCalls", context.modelCalls());
        payload.put("toolCalls", context.toolCalls());
        payload.put("configVersion", record.getSnapshotVersion());
        payload.put("planVersion", state == null || state.approvedRoutePlan() == null
                ? null : state.approvedRoutePlan().planVersion());
        payload.put("delegations", state == null ? List.of() : state.delegations());
        if (facts != null && facts.route() != null && facts.route().datasetKey() != null) {
            payload.put("demoSource", facts.route().datasetKey().endsWith(":demo"));
        }
        payload.put("dataVersion", state == null ? null : state.sourceDataVersion());
        payload.put("resultVersion", facts != null && facts.resultVersion() != null
                ? facts.resultVersion() : (state == null ? null : state.resultVersion()));
        // 后端确认范围随回答一起下发：前端「已确认范围」读这里，不靠提交前的筛选值猜
        if (facts != null && facts.route() != null && facts.route().pinnedContext()) {
            payload.put("scope", routePayload(facts.route(), state == null ? null : state.approvedRoutePlan()));
        }
        payload.put("trusted", trustedPayload(facts));
        payload.put("gate", gatePayload(report, corrected));
        payload.put("degraded", degraded);
        payload.put("conditionals", conditionPayloads(facts, state));
        return payload;
    }

    private Map<String, Object> trustedPayload(AiV2Models.TrustedFacts facts) {
        Map<String, Object> trusted = new LinkedHashMap<>();
        if (facts == null) {
            return trusted;
        }
        trusted.put("metrics", facts.metrics());
        trusted.put("chartSeries", facts.chartSeries());
        trusted.put("evidenceIds", facts.evidenceIds());
        trusted.put("metricContractVersion", facts.metricContractVersion());
        trusted.put("policyVersion", facts.policyVersion());
        trusted.put("resultVersion", facts.resultVersion());
        trusted.put("missingData", facts.missingData());
        // 契约覆盖旧引擎的字段清单：谁被改了、原值多少、契约给了什么，一起留痕
        trusted.put("metricContractOverride", facts.metricOverrides());
        // 数字来源必须一眼可见：没冻结 QueryContext 时只有旧引擎的估计值，不能叫可信
        trusted.put("source", facts.route() != null && facts.route().pinnedContext() ? "L6" : "LEGACY_ENGINE");
        return trusted;
    }

    private Map<String, Object> gatePayload(AiV2Models.GateReport report, boolean corrected) {
        Map<String, Object> gate = new LinkedHashMap<>();
        if (report == null) {
            return gate;
        }
        gate.put("passed", report.passed());
        gate.put("missingItems", report.missingItems());
        gate.put("checks", report.checks());
        gate.put("corrected", corrected);
        gate.put("degraded", !report.passed());
        return gate;
    }

    private List<Map<String, Object>> conditionPayloads(AiV2Models.TrustedFacts facts, AiExecutionState state) {
        Map<String, AiV2Models.ConditionalOutcome> merged = new LinkedHashMap<>();
        if (facts != null) {
            for (AiV2Models.ConditionalOutcome outcome : facts.conditionals()) {
                merged.put(outcome.ruleId(), outcome);
            }
        }
        for (AiV2Models.ConditionalOutcome outcome : state.conditionals()) {
            merged.putIfAbsent(outcome.ruleId(), outcome);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (AiV2Models.ConditionalOutcome outcome : merged.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ruleId", outcome.ruleId());
            item.put("verdict", outcome.verdict());
            item.put("reason", outcome.reason());
            item.put("policyVersion", outcome.policyVersion());
            item.put("details", outcome.details());
            out.add(item);
        }
        return out;
    }

    private Map<String, Object> completedPayload(Map<String, Object> payload, AiRunContext context,
                                                 AiExecutionState state) {
        Map<String, Object> data = new LinkedHashMap<>(payload);
        data.put("modelCalls", context.modelCalls());
        data.put("toolCalls", context.toolCalls());
        data.put("elapsedMs", state == null ? 0 : elapsed(context));
        data.put("toolTrace", context.toolTrace());
        return data;
    }

    private Map<String, Object> cancelledPayload(String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        return payload;
    }

    private Map<String, Object> extraOf(AiV2Models.EngineAnswer answer, AiRunContext context,
                                        AiExecutionState state) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("provider", answer == null ? "java-g2" : answer.provider());
        extra.put("modelCalls", context.modelCalls());
        extra.put("toolCalls", context.toolCalls());
        extra.put("toolTrace", context.toolTrace());
        extra.put("elapsedMs", elapsed(context));
        extra.put("configVersion", context.config() == null ? null : context.config().effectiveConfigVersion());
        extra.put("fallbackReason", answer == null ? "CLARIFICATION" : answer.fallbackReason());
        extra.put("conditionals", conditionPayloads(null, state));
        return extra;
    }

    /**
     * 只保留 L6 能证明的字段：旧引擎的 metrics/evidence/quotes/points/causes 全部不带。
     * 时间窗用冻结范围（含首尾自然日），与前端「已确认范围」一致。
     */
    private Map<String, Object> l6OnlyAnswer(AiV2Models.TrustedFacts facts, AiV2Models.NarrativeDraft narrative) {
        Map<String, Object> answer = new LinkedHashMap<>();
        AiV2Models.PinnedRoute route = facts == null ? null : facts.route();
        AiV2Models.RouteIntent intent = route == null ? null : route.intent();
        answer.put("answerText", narrative == null ? "" : narrative.text());
        answer.put("conclusion", "");
        answer.put("status", "OK");
        answer.put("provider", "l6");
        answer.put("metrics", facts == null ? Map.of() : facts.metrics());
        // 必须写字符串：内核的 MAPPER 没装 JavaTimeModule，塞 LocalDate 会让整份 payload 序列化失败
        answer.put("windowStart", intent == null || intent.startDate() == null ? null
                : intent.startDate().toString());
        answer.put("windowEnd", intent == null || intent.endDate() == null ? null
                : intent.endDate().toString());
        answer.put("metricContractVersion", facts == null ? null : facts.metricContractVersion());
        answer.put("resultVersion", facts == null ? null : facts.resultVersion());
        answer.put("legacyDropped", true);
        answer.put("legacyDroppedReason", AnswerGate.ENGINE_SCOPE_STALE);
        answer.put("evidence", Map.of("skipped", true, "reason", AnswerGate.ENGINE_SCOPE_STALE));
        answer.put("quotes", List.of());
        answer.put("points", List.of());
        return answer;
    }

    private String textOf(AiV2Models.EngineAnswer answer) {
        if (answer.narrative() != null && !answer.narrative().text().isBlank()) {
            return answer.narrative().text();
        }
        Object text = answer.answer().get("answerText");
        return text == null ? "" : String.valueOf(text);
    }

    private long elapsed(AiRunContext context) {
        return Math.max(0, System.currentTimeMillis() - context.startedAtMillis());
    }

    private String writeJson(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            // 序列化失败绝不能落一个「SUCCEEDED + 空 answer」：那样前端拿到的是一片空白，
            // 用户以为没有问题、其实答案被吞了。这里退化成显式可解释的最小载荷。
            log.warn("ai.v2 payload 序列化失败: {}", e.getMessage());
            Map<String, Object> fallback = new LinkedHashMap<>();
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("answerText", "回答已生成但无法序列化，请重试；如持续失败请联系维护者");
            answer.put("status", "DEGRADED");
            answer.put("degraded", true);
            answer.put("degradedReason", "PAYLOAD_SERIALIZATION_FAILED");
            fallback.put("answer", answer);
            fallback.put("degraded", true);
            try {
                return MAPPER.writeValueAsString(fallback);
            } catch (Exception ignored) {
                return "{\"degraded\":true,\"answer\":{\"answerText\":\"回答无法序列化\"}}";
            }
        }
    }

    private String codeOf(RuntimeException e) {
        if (e instanceof com.xiaomi.eagle.common.BusinessException business) {
            return "AI_" + business.getCode();
        }
        return "AI_FAILED";
    }

    private String messageOf(RuntimeException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? "问答执行失败" : message;
    }

    private java.time.LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return java.time.LocalDate.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 对外只读的 KPI：测试与运维都从这里读，不复制一套计数逻辑。 */
    public Map<String, Object> snapshot(AiExecutionState state) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        if (state != null) {
            snapshot.putAll(state.snapshot());
        }
        return snapshot;
    }

    /**
     * Task 2：外层 G4 验收通过后复核权限、强制冻结可追溯 Analytics DataSnapshot、沿用同一 G2 RoutePlan 执行写校验并保存正式报告。
     */
    private Map<String, Object> commitOnDemandReportAfterG4(
            AiRequestRecord record,
            AiV2Models.PinnedRoute route,
            AiV2Models.EngineAnswer answer,
            AiV2Models.TrustedFacts facts,
            AiRunContext context,
            AiExecutionState state) {
        var readPlan = state == null ? null : state.approvedRoutePlan();
        if (readPlan == null || !readPlan.onDemandReportIntent()) {
            throw new com.xiaomi.eagle.common.BusinessException(403,
                    "WRITE_NOT_AUTHORIZED: 当前 G2 执行计划未授权按需报告");
        }
        // ① G4 通过后重新核对原范围，只追加本次正式保存需要的写权限。
        var writePlan = routeGate.upgradePlan(readPlan,
                Set.of(com.xiaomi.eagle.ai.v2.harness.ExpertRole.ACTION_AGENT),
                Set.of("save_on_demand_report"), true, "G2_APPROVED_REPORT_WRITE_AFTER_G4");
        state.pinRoutePlan(writePlan);
        context.emit("route_plan_upgraded", Map.of(
                "previousPlanVersion", readPlan.planVersion(), "planVersion", writePlan.planVersion(),
                "reason", writePlan.reason()));
        if (remoteAnalyticsPort == null) {
            throw new IllegalStateException("SNAPSHOT_FREEZE_FAILED: 缺少 LocalAnalyticsPort，无法冻结 Analytics DataSnapshot");
        }
        if (onDemandReportPort == null) {
            throw new IllegalStateException("REPORT_PORT_UNAVAILABLE: 缺少 OnDemandReportPort，无法保存正式报告");
        }

        com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest pending = answer.pendingOnDemandReport();
        String callerUser = RouteHints.extractCallerUser(record.getRouteHintJson());
        String scopeSubject = (callerUser != null && !callerUser.isBlank()) ? callerUser : "ai-harness";
        List<String> platforms = route.intent() == null ? List.of() : route.intent().platforms();
        com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse tokenResp =
                remoteAnalyticsPort.issueScopeToken(
                        scopeSubject,
                        route.datasetKey(),
                        route.skus(),
                        route.skus().isEmpty(),
                        platforms);
        if (tokenResp == null || tokenResp.scopeToken() == null || tokenResp.scopeToken().isBlank()) {
            throw new IllegalStateException("SNAPSHOT_FREEZE_FAILED: 签发 ScopeRefToken 失败，无法冻结数据快照");
        }

        String effectiveDataVersion = state.sourceDataVersion() != null
                ? state.sourceDataVersion() : pending.dataVersion();
        String effectiveResultVersion = facts.resultVersion() != null
                ? facts.resultVersion()
                : (state.resultVersion() != null ? state.resultVersion() : pending.resultVersion());
        Map<String, Object> finalMetrics = (facts != null && facts.metrics() != null && !facts.metrics().isEmpty())
                ? facts.metrics() : pending.metrics();
        java.time.LocalDate toEx = route.endDate() == null
                ? java.time.LocalDate.now().plusDays(1) : route.endDate().plusDays(1);

        com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest createSnapReq =
                new com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest(
                        record.getRequestId(),
                        route.datasetKey(),
                        route.skus(),
                        platforms,
                        route.startDate(),
                        toEx,
                        route.metricContractVersion(),
                        route.policyVersion(),
                        effectiveDataVersion,
                        effectiveResultVersion,
                        "STANDARD",
                        finalMetrics,
                        facts.chartSeries(),
                        state.negativeTags(),
                        List.of(),
                        72);

        com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView frozenSnap = null;
        RuntimeException lastSnapErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (context.cancelled() || context.requestRemainingMillis() <= 0) {
                break;
            }
            try {
                frozenSnap = remoteAnalyticsPort.createSnapshot(tokenResp.scopeToken(), createSnapReq);
                if (frozenSnap != null && frozenSnap.snapshotId() != null
                        && frozenSnap.snapshotId().startsWith("ds-")
                        && frozenSnap.contentDigest() != null && !frozenSnap.contentDigest().isBlank()) {
                    break;
                }
            } catch (RuntimeException snapEx) {
                lastSnapErr = snapEx;
                log.warn("analytics DataSnapshot freeze attempt={} failed requestId={} msg={}",
                        attempt + 1, record.getRequestId(), snapEx.getMessage());
            }
        }
        if (frozenSnap == null || frozenSnap.snapshotId() == null || !frozenSnap.snapshotId().startsWith("ds-")
                || frozenSnap.contentDigest() == null || frozenSnap.contentDigest().isBlank()) {
            throw new IllegalStateException("SNAPSHOT_FREEZE_FAILED: Analytics 数据快照冻结失败，已阻断正式报告发布"
                    + (lastSnapErr == null ? "" : "（" + lastSnapErr.getMessage() + "）"), lastSnapErr);
        }

        String snapId = frozenSnap.snapshotId();
        String snapDigest = frozenSnap.contentDigest();
        String snapDataVersion = frozenSnap.dataVersion() != null ? frozenSnap.dataVersion() : effectiveDataVersion;
        String snapResultVersion = frozenSnap.resultVersion() != null ? frozenSnap.resultVersion() : effectiveResultVersion;
        String snapMetricContractVersion = frozenSnap.metricContractVersion() != null
                ? frozenSnap.metricContractVersion() : route.metricContractVersion();
        String finalConclusion = answer.narrative() != null && !answer.narrative().conclusion().isBlank()
                ? answer.narrative().conclusion() : pending.conclusion();

        com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest finalReq =
                new com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest(
                        pending.idempotencyKey(),
                        pending.sessionId(),
                        pending.requestId(),
                        pending.ownerUser(),
                        pending.reportType(),
                        pending.bizDate(),
                        pending.scopeKey(),
                        pending.datasetKey(),
                        pending.sku(),
                        route.skus(),
                        snapId,
                        snapDigest,
                        pending.headline(),
                        pending.factsSentence(),
                        finalConclusion,
                        finalMetrics,
                        pending.trend(),
                        pending.coreIssues(),
                        pending.evidence(),
                        pending.suggestions(),
                        pending.verificationChecks(),
                        pending.analysisSnapshotId(),
                        snapDataVersion,
                        snapResultVersion,
                        snapMetricContractVersion,
                        route.startDate(),
                        route.endDate(),
                        platforms,
                        Boolean.TRUE
                );

        com.xiaomi.eagle.ai.v2.spring.V2ToolSession g3Session =
                new com.xiaomi.eagle.ai.v2.spring.V2ToolSession(route, context, state, MAPPER);
        com.xiaomi.eagle.ai.v2.harness.G3ToolSecurityMiddleware g3 =
                new com.xiaomi.eagle.ai.v2.harness.G3ToolSecurityMiddleware(
                        writePlan, g3Session, new com.xiaomi.eagle.ai.v2.harness.ResultRegistry(), MAPPER);
        com.xiaomi.eagle.ai.v2.harness.ActionExpertToolbox actionBox =
                new com.xiaomi.eagle.ai.v2.harness.ActionExpertToolbox(g3, onDemandReportPort);
        com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportResponse saved = actionBox.executeSave(finalReq);
        if (saved == null || saved.versionId() == null) {
            throw new IllegalStateException("ReportService 未返回有效正式报告版本 ID");
        }
        Map<String, Object> reportExtra = new LinkedHashMap<>();
        reportExtra.put("reportId", saved.recordId());
        reportExtra.put("versionId", saved.versionId());
        reportExtra.put("versionNo", saved.versionNo());
        reportExtra.put("reportType", saved.reportType());
        reportExtra.put("mode", saved.mode());
        reportExtra.put("analysisSnapshotId", pending.analysisSnapshotId());
        reportExtra.put("dataSnapshotId", snapId);
        reportExtra.put("dataSnapshotDigest", snapDigest);
        reportExtra.put("dataVersion", snapDataVersion);
        reportExtra.put("resultVersion", snapResultVersion);
        reportExtra.put("planVersion", writePlan.planVersion());
        reportExtra.put("reportUrl", "/#/reports?versionId=" + saved.versionId());
        return reportExtra;
    }

    /** 保留给上层做「本轮涉及哪些任务」的解释，避免重复解析 route hint。 */
    public Set<String> tasksOf(AiRequestRecord record) {
        AiV2Models.RouteIntent intent = RouteHints.decode(record.getRouteHintJson(), record);
        Set<String> tasks = new LinkedHashSet<>();
        if (intent.task() != null) {
            tasks.add(intent.task());
        }
        return tasks;
    }
}
