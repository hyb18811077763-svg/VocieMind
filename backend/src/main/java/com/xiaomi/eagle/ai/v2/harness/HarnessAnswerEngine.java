package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDatasetScope;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import com.xiaomi.eagle.ai.v2.spring.V2ToolSession;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.query.EvidenceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * VoiceMind V2.1 原生 {@code HarnessAgent} 阶段二主控执行引擎：
 * <ul>
 *   <li><b>T1_DIRECT</b>：保留 Java 权威直查（经 {@link G3ToolSecurityMiddleware} 直连 Analytics），0 子专家委托；</li>
 *   <li><b>HARNESS</b>：由原生 {@code HarnessAgent} 按问题与中间结果自选数据/证据/巡检专家，共享 {@link ResultRegistry} 事实引用后汇总收口；历史 T2/T3 记录同样走这一路；</li>
 *   <li><b>按需日报</b>：严格校验同范围同口径与最新 {@code dataVersion}，仅生成候选报告载荷交外层 G4 验收，验收通过后才冻结 {@code DataSnapshot} 并经 G3 写库。</li>
 * </ul>
 */
@Slf4j
@Component
public class HarnessAnswerEngine implements AiAnswerEngine {

    private static final String HARNESS_CONTROLLER_PROMPT = """
            你是 VoiceMind 统一 Harness 主控智能体（计划版本=v%PLAN_VER%）。
            已冻结授权范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%，任务=%TASK%，条件归因=%CONDITIONAL%。
            本轮 G2 获批专家：%ALLOWED_EXPERTS%。G3 会按同一份白名单、并发与全局预算拦截越权调用。
            执行准则：
            1. 先判断回答本问题所需的最少专家：概览/趋势/对比/排行先委派 data_agent；原因/原话/诉求委派 evidence_agent；异动/巡检/风险筛查委派 inspection_agent。
            2. 使用原生 agent_spawn 同步委派（禁止 timeout_seconds=0，禁止 expose_to_user=true）；agent_id 只能是 data_agent / evidence_agent / inspection_agent；label 可省略，填写时必须与 agent_id 完全相同，否则 G3 会以 INVALID_EXPERT_LABEL 拒绝。只能调用 agent_spawn / agent_send / finalize_answer，不要直接调用 task_list 等控制工具。可根据上一专家返回的中间结果决定是否追加第二类专家，同一专家追问使用 agent_send。
            3. 条件问句：先由 data_agent 取得 MetricPolicy 三态判定；FALSE 或 UNDETERMINED 时遵守策略，不强查原因；TRUE 才追加 evidence_agent。
            4. 严禁委派未获批专家，严禁编造指标数字或评论 ID；所有事实必须来自工具返回并登记到 ResultRegistry。
            5. 汇总各专家事实后，调用一次 finalize_answer 提交最终答案、一句话结论、真实 evidence_ids 与 condition_claim。
            """;

    private static final String STAGE2_REPORT_EVIDENCE_PROMPT = """
            你是 VoiceMind 阶段二原生主控智能体，正在为按需报告补齐证据。计划版本 v%PLAN_VER%。
            授权范围：数据集=%DATASET%，商品=%SKUS%，时间=%FROM%~%TO%。
            仅同步委托 evidence_agent 查找真实评论证据，不保存报告，不更改范围。
            委托完成后调用 finalize_answer 提交证据引用。获批专家：%ALLOWED_EXPERTS%。
            """;

    private final HarnessRuntimeFactory runtimeFactory;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final EvidenceService evidenceService;
    private final ConditionalTriggerGate conditionalGate;
    private final AnalysisSnapshotStore snapshotStore;
    private final OnDemandReportPort onDemandReportPort;
    private final LocalAnalyticsPort remoteAnalyticsPort;
    private final ObjectMapper objectMapper;
    private final long analysisTimeoutMs;
    private final boolean onDemandReportEnabled;
    private final boolean snapshotReuseEnabled;

    /** 回退开关：true 时恢复旧 T2/T3 规划策略；默认统一 Harness。 */
    @Value("${eagle.ai.v2.legacy-planning-enabled:false}")
    private boolean legacyPlanningEnabled;

    @Autowired
    public HarnessAnswerEngine(HarnessRuntimeFactory runtimeFactory,
                               MetricService metricService,
                               MetricPolicy metricPolicy,
                               EvidenceService evidenceService,
                               ConditionalTriggerGate conditionalGate,
                               AnalysisSnapshotStore snapshotStore,
                               @Autowired(required = false) OnDemandReportPort onDemandReportPort,
                               @Autowired(required = false) LocalAnalyticsPort remoteAnalyticsPort,
                               ObjectMapper objectMapper,
                               @Value("${eagle.ai.migrated-chat.analysis-timeout-ms:35000}") long analysisTimeoutMs,
                               @Value("${eagle.ai.v2.on-demand-report-enabled:true}") boolean onDemandReportEnabled,
                               @Value("${eagle.ai.v2.snapshot-reuse-enabled:true}") boolean snapshotReuseEnabled) {
        this.runtimeFactory = runtimeFactory;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.evidenceService = evidenceService;
        this.conditionalGate = conditionalGate;
        this.snapshotStore = snapshotStore;
        this.onDemandReportPort = onDemandReportPort;
        this.remoteAnalyticsPort = remoteAnalyticsPort;
        this.objectMapper = objectMapper;
        this.analysisTimeoutMs = Math.max(2000L, analysisTimeoutMs);
        this.onDemandReportEnabled = onDemandReportEnabled;
        this.snapshotReuseEnabled = snapshotReuseEnabled;
    }

    @Override
    public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request,
                                          AiRunContext context,
                                          AiExecutionState state) {
        AiV2Models.PinnedRoute route = request.pinnedRoute();
        // ① 未锁定商品或数据集范围时直接返回显式降级结果，绝不基于未授权范围伪造指标。
        if (route == null || !route.pinnedContext()) {
            return unpinnedDegradedAnswer();
        }
        return AiDatasetScope.withDataset(route.datasetKey(), () -> runHarness(request, route, context, state));
    }

    private AiV2Models.EngineAnswer runHarness(AiV2Models.EngineRequest request,
                                               AiV2Models.PinnedRoute route,
                                               AiRunContext context,
                                               AiExecutionState state) {
        // ① 读取 G2 签发的不可变 RoutePlan（若单测直调引擎未预置则按相同规则补齐），固化本轮范围与预算。
        RoutePlan plan = request.routePlan();
        if (plan == null) {
            boolean fallbackReportIntent = RoutePlanPlanner.isReportIntent(request.question());
            ExecutionBudget budget = new ExecutionBudget(context, 2, 3);
            plan = RoutePlanPlanner.plan(route, budget, fallbackReportIntent, legacyPlanningEnabled);
        }
        state.pinRoutePlan(plan);
        boolean reportIntent = plan.onDemandReportIntent();

        V2ToolSession session = new V2ToolSession(route, context, state, objectMapper);
        V2L6Toolbox rawToolbox = new V2L6Toolbox(session, metricService, metricPolicy, evidenceService, conditionalGate);
        ResultRegistry registry = new ResultRegistry();
        G3ToolSecurityMiddleware g3 = new G3ToolSecurityMiddleware(plan, session, registry, objectMapper);

        if (context != null) {
            context.emit("harness_planned", Map.of(
                    "planVersion", plan.planVersion(),
                    "mode", plan.mode().name(),
                    "allowedExperts", plan.allowedExperts().stream().map(Enum::name).toList(),
                    "writeAuthorized", plan.writeAuthorized(),
                    "onDemandReportIntent", reportIntent));
        }

        // ② 按需日报走独立快照核验与候选拼装分支，不在阶段二内部提前落库。
        if (reportIntent) {
            return runOnDemandReportBranch(request, route, plan, g3, rawToolbox, registry, context, state);
        }

        // ③ Java 只分流 T1 直查与统一 Harness；历史 T2/T3 记录同样进入 Harness，由主控自选专家。
        if (plan.mode() == ExecutionMode.T1_DIRECT) {
            executeT1Direct(g3, rawToolbox);
        } else {
            executeStage2NativeHarness(
                    HARNESS_CONTROLLER_PROMPT, request, route, plan, g3, rawToolbox, registry, context, state);
        }

        // ④ 条件证据不足时由 G4 验收处理，不再绕过 Harness 用 Java 补做专家任务。
        boolean conditional = route.intent() != null && route.intent().conditional();
        if (conditional && state.trendCompleted() && !hasT002Outcome(state)) {
            reconcileMissingT002(state);
        }
        if (plan.mode() != ExecutionMode.T1_DIRECT && state.finalizedDraft() == null) {
            if (!state.hasAnyTrustedFact()) {
                // ⑤ 没有任何可验收事实：明确失败，不伪造部分交付。
                String reason = "HARNESS_RESULT_INCOMPLETE";
                String message = "专家协作未返回可验收结果，请重试。";
                return new AiV2Models.EngineAnswer(AiV2Models.NarrativeDraft.of(message, "harness"),
                        "harness", "FAILED", Map.of("answerText", message, "status", "FAILED"),
                        Set.of(), List.of(), Map.of(), List.of(), Set.of(), List.of(), List.of(reason),
                        route.metricContractVersion(), null, reason, route.startDate(), route.endDate());
            }
            // ⑤ 已有通过 G3 的事实但主控未完成收口（超时/预算耗尽）：交付经 G4 校验的部分结论并标缺项。
            AiV2Models.EngineAnswer partial = buildEngineAnswer(route, plan, registry, state,
                    "harness-partial", null);
            List<String> missing = new ArrayList<>();
            missing.add(com.xiaomi.eagle.ai.v2.AnswerGate.CONTRACT_MISSING
                    + "HARNESS_PARTIAL_DELIVERY（专家协作在预算/时限内未完成收口，仅交付已验证事实）");
            missing.addAll(partial.missingData());
            Map<String, Object> body = new LinkedHashMap<>(partial.answer());
            body.put("partial", true);
            body.put("status", "PARTIAL");
            return new AiV2Models.EngineAnswer(partial.narrative(), "harness-partial", "PARTIAL", body,
                    partial.taskIds(), partial.evidenceIds(), partial.metrics(), partial.chartSeries(),
                    partial.allowedNumbers(), partial.conditionals(), missing,
                    partial.metricContractVersion(), partial.resultVersion(), null,
                    partial.scopeFrom(), partial.scopeTo(), partial.pendingOnDemandReport());
        }

        String provider = plan.mode() == ExecutionMode.T1_DIRECT ? "harness-t1_direct"
                : (plan.mode() == ExecutionMode.HARNESS ? "harness"
                : "harness-" + plan.mode().name().toLowerCase(Locale.ROOT));
        return buildEngineAnswer(route, plan, registry, state, provider, null);
    }

    /** T1 极速直查：Java 经 G3 直接取 Analytics L6 权威指标，不启动任何子 Agent。 */
    private void executeT1Direct(G3ToolSecurityMiddleware g3, V2L6Toolbox rawToolbox) {
        g3.invokeDelegate(ExpertRole.DATA_AGENT, "summarize_metrics", rawToolbox::summarizeMetrics);
    }

    /** T2 / T3：进入原生 HarnessAgent 的执行阶段，经 AgentSpawnTool 分发获批叶子专家。 */
    private void executeStage2NativeHarness(String template,
                                            AiV2Models.EngineRequest request,
                                            AiV2Models.PinnedRoute route,
                                            RoutePlan plan,
                                            G3ToolSecurityMiddleware g3,
                                            V2L6Toolbox rawToolbox,
                                            ResultRegistry registry,
                                            AiRunContext context,
                                            AiExecutionState state) {
        if (runtimeFactory == null || !runtimeFactory.modelReady(context) || !canInvokeModel(context, state)) {
            return;
        }
        List<String> allowedAgentIds = plan.allowedExperts().stream()
                .map(G3AgentScopeMiddleware::agentIdFor)
                .filter(id -> !id.isBlank())
                .toList();
        String task = route.intent() == null || route.intent().task() == null ? "OVERVIEW" : route.intent().task();
        boolean conditional = route.intent() != null && route.intent().conditional();
        String sourceNote = route.datasetKey() != null && route.datasetKey().endsWith(":demo")
                ? "\n\n数据来源：演示合成评论。引用评论原文时必须明确写“演示评论原文”，不得称为真实客户原话。"
                : "";
        String sysPrompt = template
                .replace("%PLAN_VER%", String.valueOf(plan.planVersion()))
                .replace("%DATASET%", String.valueOf(route.datasetKey()))
                .replace("%SKUS%", String.valueOf(route.skus()))
                .replace("%FROM%", String.valueOf(route.startDate()))
                .replace("%TO%", String.valueOf(route.endDate()))
                .replace("%TASK%", task)
                .replace("%CONDITIONAL%", String.valueOf(conditional))
                .replace("%ALLOWED_EXPERTS%", String.join(", ", allowedAgentIds))
                + sourceNote;

        long timeoutBudget = Math.min(analysisTimeoutMs, Math.max(1500L, state.remainingMillis()));
        runtimeFactory.runStage2Controller(
                sysPrompt,
                request.question(),
                route,
                plan,
                g3,
                rawToolbox,
                onDemandReportPort,
                registry,
                context,
                state,
                timeoutBudget);
    }

    /** 按需日报分支：先核对会话已验收快照与远端最新 dataVersion，不一致则在预算内重查，最后仅返回候选报告供外层 G4 验收。 */
    private AiV2Models.EngineAnswer runOnDemandReportBranch(AiV2Models.EngineRequest request,
                                                            AiV2Models.PinnedRoute route,
                                                            RoutePlan plan,
                                                            G3ToolSecurityMiddleware g3,
                                                            V2L6Toolbox rawToolbox,
                                                            ResultRegistry registry,
                                                            AiRunContext context,
                                                            AiExecutionState state) {
        if (!onDemandReportEnabled) {
            return new AiV2Models.EngineAnswer(
                    AiV2Models.NarrativeDraft.of("按需生成日报开关已关闭，请稍后重试或使用常规问答。", "harness-on-demand-disabled"),
                    "harness-on-demand-disabled",
                    "DEGRADED",
                    Map.of("answerText", "按需生成日报开关已关闭"),
                    Set.of(),
                    List.of(),
                    Map.of(),
                    List.of(),
                    Set.of(),
                    List.of(),
                    List.of("ON_DEMAND_REPORT_DISABLED"),
                    route.metricContractVersion(),
                    null,
                    "ON_DEMAND_REPORT_DISABLED",
                    route.startDate(),
                    route.endDate());
        }

        // ① 探测当前范围最新源数据修订号 dataVersion，仅当会话快照通过 G4 且范围/口径/dataVersion 完全一致时才允许复用。
        Optional<AnalysisSnapshotEntity> cachedSnap = (snapshotReuseEnabled && snapshotStore != null)
                ? snapshotStore.latestForSession(request.ownerHash(), request.sessionId())
                : Optional.empty();
        String probedDataVersion = (snapshotReuseEnabled && cachedSnap.isPresent())
                ? probeCurrentDataVersion(route)
                : null;
        boolean sameScopeAndVersion = snapshotReuseEnabled
                && snapshotStore != null
                && cachedSnap.isPresent()
                && probedDataVersion != null
                && snapshotStore.isReusable(cachedSnap.get(), route, probedDataVersion);
        Map<String, Object> prevFindings = (snapshotStore == null || !sameScopeAndVersion || cachedSnap.isEmpty())
                ? Map.of() : snapshotStore.readFindings(cachedSnap.get());
        String reusedAnalysisSnapId = sameScopeAndVersion ? cachedSnap.get().getId() : null;

        if (sameScopeAndVersion && !prevFindings.isEmpty()) {
            restoreVerifiedFindings(prevFindings, state);
            state.setSourceDataVersion(cachedSnap.get().getDataVersion());
            state.setResultVersion(cachedSnap.get().getResultVersion());
        }

        // ② 无法证明版本一致或缺少可信指标时，按当前权限与预算重新查询 Analytics，绝不复用旧快照。
        boolean reQueried = !sameScopeAndVersion || prevFindings.isEmpty() || state.trustedMetrics().isEmpty();
        boolean harnessAvailable = runtimeFactory != null && runtimeFactory.modelReady(context);
        if (reQueried) {
            if (!harnessAvailable) {
                return reportBranchFailure(route, "HARNESS_MODEL_UNAVAILABLE",
                        "当前快照无法复用，且 AI 模型不可用。请恢复模型服务后重新生成日报。");
            }
            executeStage2NativeHarness(HARNESS_CONTROLLER_PROMPT, request, route, plan,
                    g3, rawToolbox, registry, context, state);
            if (state.trustedMetrics().isEmpty() || state.finalizedDraft() == null) {
                return reportBranchFailure(route, "HARNESS_RESULT_INCOMPLETE",
                        "主控未完成补查或缺少可信指标，请重试。");
            }
            reusedAnalysisSnapId = null;
        } else if (harnessAvailable && RoutePlanPlanner.needsSupplementalEvidence(state) && state.usable()) {
            executeStage2NativeHarness(STAGE2_REPORT_EVIDENCE_PROMPT, request, route, plan,
                    g3, rawToolbox, registry, context, state);
            if (state.sourceDataVersion() != null && !Objects.equals(probedDataVersion, state.sourceDataVersion())) {
                reusedAnalysisSnapId = null;
            }
        }

        // ③ 组装候选报告命令挂入 EngineAnswer，交由外层 AiExecutionKernel 完成 G4 五道校验后再执行快照冻结与保存。
        String effectiveDataVersion = state.sourceDataVersion() != null ? state.sourceDataVersion() : probedDataVersion;
        String effectiveResultVersion = state.resultVersion() != null
                ? state.resultVersion()
                : (state.primaryComputation() == null ? null : state.primaryComputation().snapshot().resultVersion());
        ReportContractDtos.OnDemandReportRequest candidateReq = ReportSkillComposer.compose(
                "ondemand:" + request.sessionId() + ":" + request.requestId(),
                request.sessionId(),
                request.requestId(),
                request.ownerHash(),
                route,
                state,
                sameScopeAndVersion && reusedAnalysisSnapId != null ? prevFindings : Map.of(),
                reusedAnalysisSnapId,
                null,
                null,
                effectiveDataVersion,
                effectiveResultVersion,
                route.metricContractVersion());

        if (state.trustedMetrics().isEmpty() && candidateReq.metrics() != null && !candidateReq.metrics().isEmpty()) {
            state.putTrustedMetrics(candidateReq.metrics());
        }
        state.markTaskExecuted("ON_DEMAND_REPORT");

        AiV2Models.EngineAnswer draftAnswer = buildEngineAnswer(
                route, plan, registry, state, "harness-on-demand-report", Map.of());
        return draftAnswer.withPendingOnDemandReport(candidateReq);
    }

    private AiV2Models.EngineAnswer reportBranchFailure(AiV2Models.PinnedRoute route, String code, String message) {
        return new AiV2Models.EngineAnswer(
                AiV2Models.NarrativeDraft.of(message, "harness-on-demand-failed"),
                "harness-on-demand-failed", "FAILED", Map.of("answerText", message, "status", "FAILED"),
                Set.of(), List.of(), Map.of(), List.of(), Set.of(), List.of(), List.of(code),
                route.metricContractVersion(), null, code, route.startDate(), route.endDate());
    }

    @SuppressWarnings("unchecked")
    private void restoreVerifiedFindings(Map<String, Object> prevFindings, AiExecutionState state) {
        if (prevFindings.get("metrics") instanceof Map<?, ?> m && !m.isEmpty()) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            state.putTrustedMetrics(copy);
        }
        if (prevFindings.get("chartSeries") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> cm) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    cm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    state.addChartSeries(copy);
                }
            }
        }
        if (prevFindings.get("negativeTags") instanceof List<?> list && !list.isEmpty()) {
            List<Map<String, Object>> tags = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> tm) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    tm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    tags.add(copy);
                }
            }
            state.setNegativeTags(tags);
        }
        if (prevFindings.get("evidenceRows") instanceof List<?> rows) {
            List<Map<String, Object>> copiedRows = new ArrayList<>();
            for (Object item : rows) {
                if (item instanceof Map<?, ?> em) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    em.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    copiedRows.add(copy);
                }
            }
            List<String> evIds = prevFindings.get("evidenceIds") instanceof List<?> ids
                    ? ids.stream().map(String::valueOf).toList() : List.of();
            state.addEvidenceRows(copiedRows, evIds);
        }
    }

    private String probeCurrentDataVersion(AiV2Models.PinnedRoute route) {
        if (remoteAnalyticsPort == null || route == null || !route.pinnedContext()) {
            return null;
        }
        try {
            List<String> platforms = route.intent() == null ? List.of() : route.intent().platforms();
            ScopeTokenResponse tokenResp = remoteAnalyticsPort.issueScopeToken(
                    "ai-harness", route.datasetKey(), route.skus(), route.skus().isEmpty(), platforms);
            if (tokenResp == null || tokenResp.scopeToken() == null || tokenResp.scopeToken().isBlank()) {
                return null;
            }
            java.time.LocalDate toEx = route.endDate() == null
                    ? java.time.LocalDate.now().plusDays(1) : route.endDate().plusDays(1);
            AnalyticsReadinessResponse ready = remoteAnalyticsPort.readiness(tokenResp.scopeToken(),
                    new AnalyticsReadinessRequest(
                            route.datasetKey(),
                            route.skus(),
                            route.startDate(),
                            toEx,
                            AnalysisSnapshotStore.buildScopeKey(route),
                            platforms));
            if (ready == null || !ready.ready() || ready.dataVersion() == null || ready.dataVersion().isBlank()) {
                return null;
            }
            return ready.dataVersion().trim();
        } catch (RuntimeException ex) {
            log.warn("probeCurrentDataVersion failed dataset={} msg={}", route.datasetKey(), ex.getMessage());
            return null;
        }
    }

    private AiV2Models.EngineAnswer buildEngineAnswer(AiV2Models.PinnedRoute route,
                                                      RoutePlan plan,
                                                      ResultRegistry registry,
                                                      AiExecutionState state,
                                                      String provider,
                                                      Map<String, Object> generatedReport) {
        Map<String, Object> draft = state.finalizedDraft();
        Map<String, Object> metrics = new LinkedHashMap<>(state.trustedMetrics());
        String resultVersion = state.resultVersion() != null ? state.resultVersion()
                : (state.primaryComputation() == null ? null
                : state.primaryComputation().snapshot().resultVersion());
        String dataVersion = state.sourceDataVersion() != null ? state.sourceDataVersion()
                : (state.primaryComputation() == null ? null
                : state.primaryComputation().snapshot().dataVersion());

        String text;
        if (generatedReport != null && !generatedReport.isEmpty()) {
            text = "已为您基于本次可信分析快照生成并保存日报（版本 #" + generatedReport.get("versionId")
                    + "，模式 " + generatedReport.get("mode") + "），可前往报告中心查看与预览 PDF。";
        } else if (draft != null && draft.get("answer") != null
                && !(state.hasAnyTrustedFact() && looksLikeToolBudgetExcuse(String.valueOf(draft.get("answer"))))) {
            text = String.valueOf(draft.get("answer"));
        } else {
            text = buildDeterministicSummary(route, state, metrics);
        }
        String conclusion = draft != null && draft.get("conclusion") != null
                && !String.valueOf(draft.get("conclusion")).isBlank()
                ? String.valueOf(draft.get("conclusion")) : firstSentence(text);

        String conditionClaim = draft != null && draft.get("conditionClaim") != null
                ? String.valueOf(draft.get("conditionClaim")) : null;
        if (conditionClaim == null && !state.conditionals().isEmpty()) {
            conditionClaim = state.conditionals().get(0).verdict();
        }

        Set<String> taskIds = new LinkedHashSet<>(state.executedTasks());
        if (route.intent() != null && "TREND_THEN_REASONS".equals(route.intent().task())
                && taskIds.contains("TREND")
                && (taskIds.contains("NEGATIVE_REASON") || (route.intent().conditional() && hasT002Outcome(state)))) {
            taskIds.add("TREND_THEN_REASONS");
        }
        if (route.intent() != null && route.intent().task() != null && taskIds.isEmpty()) {
            taskIds.add(route.intent().task());
        }

        Set<String> allowed = collectAllowed(metrics, state.chartSeries(), state.negativeTags(), state.rankingRows());
        AiV2Models.NarrativeDraft narrative = new AiV2Models.NarrativeDraft(
                text, conclusion, provider, Set.of(), taskIds, conditionClaim, List.of());

        Map<String, Object> answerBody = new LinkedHashMap<>();
        answerBody.put("answerText", text);
        answerBody.put("conclusion", conclusion);
        answerBody.put("provider", provider);
        answerBody.put("executionMode", plan.mode().name());
        answerBody.put("planVersion", plan.planVersion());
        answerBody.put("findingsCount", registry.findings().size());
        answerBody.put("delegations", state.delegations());
        answerBody.put("status", draft != null && draft.get("status") != null ? draft.get("status") : "OK");
        answerBody.put("metrics", metrics);
        answerBody.put("tags", state.negativeTags());
        answerBody.put("ranking", state.rankingRows());
        // 证据只交付被正文引用、且在 G3 已登记的证据 ID：候选工具结果不直接全量塞给页面。
        List<Map<String, Object>> selectedEvidence = selectedEvidence(state, draft);
        List<String> selectedEvidenceIds = selectedEvidence.stream()
                .map(row -> row.get("commentId") == null ? row.get("id") : row.get("commentId"))
                .filter(java.util.Objects::nonNull)
                .map(String::valueOf)
                .toList();
        answerBody.put("quotes", selectedEvidence);
        answerBody.put("charts", state.chartSeries());
        answerBody.put("resultVersion", resultVersion);
        if (dataVersion != null) {
            answerBody.put("dataVersion", dataVersion);
        }
        if (generatedReport != null && !generatedReport.isEmpty()) {
            answerBody.put("generatedReport", generatedReport);
        }

        return new AiV2Models.EngineAnswer(
                narrative,
                provider,
                String.valueOf(answerBody.get("status")),
                answerBody,
                taskIds,
                selectedEvidenceIds.isEmpty() ? state.evidenceIds() : selectedEvidenceIds,
                metrics,
                state.chartSeries(),
                allowed,
                state.conditionals(),
                List.of(),
                route.metricContractVersion(),
                resultVersion,
                null,
                route.startDate(),
                route.endDate());
    }

    private AiV2Models.EngineAnswer unpinnedDegradedAnswer() {
        return new AiV2Models.EngineAnswer(
                null,
                "unpinned-degraded",
                "DEGRADED",
                Map.of("summary", "未锁定授权商品或数据集范围，无法基于 L6 权威口径回答，请补充具体商品或时间范围。"),
                Set.of(),
                List.of(),
                Map.of(),
                List.of(),
                Set.of(),
                List.of(),
                List.of("UNPINNED_CONTEXT"),
                MetricContract.VERSION,
                null,
                "UNPINNED_CONTEXT",
                null,
                null);
    }

    private void reconcileMissingT002(AiExecutionState state) {
        MetricPolicy.PolicyVerdict verdict = state.trendPolicyVerdict();
        if (verdict == null) {
            state.addConditional(conditionalGate.decide(AiV2Models.ConditionalOutcome.RULE_T002,
                    ConditionalTriggerGate.Truth.UNDETERMINED, metricPolicy.version(),
                    List.of("未完成趋势策略判定"), state, "l6:t002"));
            return;
        }
        switch (verdict.verdict()) {
            case FALSE -> state.addConditional(conditionalGate.decide(AiV2Models.ConditionalOutcome.RULE_T002,
                    ConditionalTriggerGate.Truth.FALSE, metricPolicy.version(), verdict.reasons(), state, "l6:t002"));
            case UNDETERMINED -> state.addConditional(conditionalGate.decide(AiV2Models.ConditionalOutcome.RULE_T002,
                    ConditionalTriggerGate.Truth.UNDETERMINED, metricPolicy.version(), verdict.reasons(), state, "l6:t002"));
            case TRUE -> state.addConditional(new AiV2Models.ConditionalOutcome(
                    AiV2Models.ConditionalOutcome.RULE_T002,
                    AiV2Models.ConditionalOutcome.NOT_TRIGGERED,
                    "条件成立但未执行原因分析工具", metricPolicy.version(), verdict.reasons()));
        }
    }

    private boolean hasT002Outcome(AiExecutionState state) {
        return state.conditionals().stream()
                .anyMatch(c -> AiV2Models.ConditionalOutcome.RULE_T002.equals(c.ruleId()));
    }

    /** 按 finalize_answer 引用的证据 ID 选取、去重；没引用时回退本轮已登记证据。 */
    private List<Map<String, Object>> selectedEvidence(AiExecutionState state, Map<String, Object> draft) {
        List<Map<String, Object>> rows = state.evidenceRows();
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<String> cited = new ArrayList<>();
        Object raw = draft == null ? null : draft.get("evidenceIds");
        if (raw instanceof List<?> list) {
            list.forEach(v -> { if (v != null && !String.valueOf(v).isBlank()) cited.add(String.valueOf(v).trim()); });
        } else if (raw != null) {
            for (String part : String.valueOf(raw).split("[,，\s]+")) {
                if (!part.isBlank()) cited.add(part.trim());
            }
        }
        if (cited.isEmpty()) {
            return dedupeEvidence(rows);
        }
        java.util.Set<String> wanted = new java.util.LinkedHashSet<>(cited);
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object id = row.get("commentId") == null ? row.get("id") : row.get("commentId");
            if (id != null && wanted.contains(String.valueOf(id))) {
                filtered.add(row);
            }
        }
        return filtered.isEmpty() ? dedupeEvidence(rows) : dedupeEvidence(filtered);
    }

    private List<Map<String, Object>> dedupeEvidence(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            Object id = row.get("commentId") == null ? row.get("id") : row.get("commentId");
            String key = id == null ? String.valueOf(row.get("content")) : String.valueOf(id);
            if (seen.add(key)) {
                out.add(row);
            }
        }
        return out;
    }

    private String buildDeterministicSummary(AiV2Models.PinnedRoute route,
                                             AiExecutionState state,
                                             Map<String, Object> metrics) {
        StringBuilder sb = new StringBuilder();
        String skuText = (route.skus() == null || route.skus().isEmpty())
                ? "全盘商品" : ("商品 " + String.join(",", route.skus()));
        if (route.datasetKey() != null && route.datasetKey().endsWith(":demo")) {
            sb.append("演示数据：");
        }
        sb.append("范围 ").append(route.startDate()).append(" ~ ").append(route.endDate())
                .append("（").append(skuText).append("）：");
        Object t = metrics.get("T");
        Object n = metrics.get("N");
        Object ratio = metrics.get("RATIO_N_T");
        if (t != null) {
            sb.append("共 ").append(t).append(" 条评论，负面 ").append(n == null ? 0 : n).append(" 条");
            if (ratio != null) {
                sb.append("（差评率 ").append(ratio).append("%）");
            }
            sb.append("。");
        } else {
            sb.append("已完成 L6 数据核验。");
        }
        for (AiV2Models.ConditionalOutcome outcome : state.conditionals()) {
            sb.append(" 条件 ").append(outcome.ruleId()).append(" 判定：").append(outcome.verdict())
                    .append("（").append(outcome.reason()).append("）。");
        }
        if (!state.negativeTags().isEmpty()) {
            sb.append("主要负面标签：");
            List<String> names = new ArrayList<>();
            for (Map<String, Object> tag : state.negativeTags()) {
                names.add(String.valueOf(tag.get("tagName")) + "(" + tag.get("negativeCount") + "条)");
            }
            sb.append(String.join("、", names)).append("。");
        }
        return sb.toString();
    }

    private static boolean looksLikeToolBudgetExcuse(String text) {
        if (text == null) {
            return false;
        }
        return text.contains("TOOL_BUDGET_EXHAUSTED")
                || text.contains("数据不可用，无法作答")
                || text.contains("工具预算耗尽");
    }

    private String firstSentence(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        int idx = text.indexOf('。');
        return idx > 0 ? text.substring(0, idx + 1) : text;
    }

    private Set<String> collectAllowed(Map<String, Object> metrics,
                                       List<Map<String, Object>> charts,
                                       List<Map<String, Object>> tags,
                                       List<Map<String, Object>> ranking) {
        List<Object> values = new ArrayList<>();
        collectNumbers(metrics, values);
        collectNumbers(charts, values);
        collectNumbers(tags, values);
        collectNumbers(ranking, values);
        return AnswerGate.allowedOf(values.toArray());
    }

    private void collectNumbers(Object value, List<Object> out) {
        if (value == null) {
            return;
        }
        if (value instanceof Number) {
            out.add(value);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> collectNumbers(v, out));
        } else if (value instanceof Iterable<?> iter) {
            iter.forEach(v -> collectNumbers(v, out));
        }
    }

    private boolean canInvokeModel(AiRunContext context, AiExecutionState state) {
        if (context == null || (state != null && !state.usable())) {
            return false;
        }
        boolean agentEnabled = context.runtime() == null || context.runtime().agentEnabled();
        return agentEnabled
                && !context.cancelled()
                && context.modelRemainingMillis() > 0
                && context.requestRemainingMillis() > 0
                && context.modelCalls() < context.maxModelCalls();
    }
}
