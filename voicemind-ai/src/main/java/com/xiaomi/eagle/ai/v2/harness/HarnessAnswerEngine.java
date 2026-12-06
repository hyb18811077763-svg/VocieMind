package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDatasetScope;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.spring.LegacyAiAnswerEngine;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import com.xiaomi.eagle.ai.v2.spring.V2ReActAnswerEngine;
import com.xiaomi.eagle.ai.v2.spring.V2ToolSession;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.query.EvidenceService;
import io.agentscope.core.tool.Toolkit;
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
 * VoiceMind V2.1 单主控自主编排引擎（HarnessAgent）：
 * <ul>
 *   <li>T1 极速直查：Java 直接经 G3 调 L6，0 Subagent 模型开销；</li>
 *   <li>T2 单专家：委派单个专业 Subagent（Data / Evidence / Inspection）；</li>
 *   <li>T3 多专家协同：按依赖顺序动态编排 DataAgent → EvidenceAgent/InspectionAgent 共享 {@link ResultRegistry}；</li>
 *   <li>按需日报分支 B1~B6：复用会话已验收 {@link AnalysisSnapshotStore}，缺证补查后经 ActionAgent 保存至 ReportService。</li>
 * </ul>
 */
@Slf4j
@Component
public class HarnessAnswerEngine implements AiAnswerEngine {

    private static final String DATA_PROMPT = """
            你是 VoiceMind 数据分析专家（DataAgent）。冻结范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%。
            只调用 DataAgent 工具获取指标/趋势/排行/对比，严禁自造数字；完成后调用 finalize_answer 提交结论。
            """;

    private static final String EVIDENCE_PROMPT = """
            你是 VoiceMind 评论研究专家（EvidenceAgent）。冻结范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%。
            只调用 EvidenceAgent 工具提取负面标签与原话证据，严禁自造评论 ID；完成后调用 finalize_answer 提交结论。
            """;

    private static final String INSPECTION_PROMPT = """
            你是 VoiceMind 舆情巡检专家（InspectionAgent）。冻结范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%。
            只调用巡检工具识别高风险 SKU 与异常波动，完成后调用 finalize_answer 提交结论。
            """;

    private final MigratedChatAgent agent;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final EvidenceService evidenceService;
    private final ConditionalTriggerGate conditionalGate;
    private final LegacyAiAnswerEngine legacyEngine;
    private final V2ReActAnswerEngine fallbackV2Engine;
    private final AnalysisSnapshotStore snapshotStore;
    private final OnDemandReportPort onDemandReportPort;
    private final RemoteAnalyticsPort remoteAnalyticsPort;
    private final ObjectMapper objectMapper;
    private final long analysisTimeoutMs;
    private final boolean harnessEnabled;
    private final boolean onDemandReportEnabled;
    private final boolean snapshotReuseEnabled;
    private final int harnessCanaryPercent;

    public HarnessAnswerEngine(MigratedChatAgent agent,
                               MetricService metricService,
                               MetricPolicy metricPolicy,
                               EvidenceService evidenceService,
                               ConditionalTriggerGate conditionalGate,
                               LegacyAiAnswerEngine legacyEngine,
                               V2ReActAnswerEngine fallbackV2Engine,
                               AnalysisSnapshotStore snapshotStore,
                               OnDemandReportPort onDemandReportPort,
                               ObjectMapper objectMapper,
                               long analysisTimeoutMs,
                               boolean harnessEnabled) {
        this(agent, metricService, metricPolicy, evidenceService, conditionalGate, legacyEngine, fallbackV2Engine,
                snapshotStore, onDemandReportPort, null, objectMapper, analysisTimeoutMs,
                harnessEnabled, true, true, 100);
    }

    public HarnessAnswerEngine(MigratedChatAgent agent,
                               MetricService metricService,
                               MetricPolicy metricPolicy,
                               EvidenceService evidenceService,
                               ConditionalTriggerGate conditionalGate,
                               LegacyAiAnswerEngine legacyEngine,
                               V2ReActAnswerEngine fallbackV2Engine,
                               AnalysisSnapshotStore snapshotStore,
                               OnDemandReportPort onDemandReportPort,
                               ObjectMapper objectMapper,
                               long analysisTimeoutMs,
                               boolean harnessEnabled,
                               boolean onDemandReportEnabled) {
        this(agent, metricService, metricPolicy, evidenceService, conditionalGate, legacyEngine, fallbackV2Engine,
                snapshotStore, onDemandReportPort, null, objectMapper, analysisTimeoutMs,
                harnessEnabled, onDemandReportEnabled, true, 100);
    }

    @Autowired
    public HarnessAnswerEngine(MigratedChatAgent agent,
                               MetricService metricService,
                               MetricPolicy metricPolicy,
                               EvidenceService evidenceService,
                               ConditionalTriggerGate conditionalGate,
                               LegacyAiAnswerEngine legacyEngine,
                               V2ReActAnswerEngine fallbackV2Engine,
                               AnalysisSnapshotStore snapshotStore,
                               @Autowired(required = false) OnDemandReportPort onDemandReportPort,
                               @Autowired(required = false) RemoteAnalyticsPort remoteAnalyticsPort,
                               ObjectMapper objectMapper,
                               @Value("${eagle.ai.migrated-chat.analysis-timeout-ms:16000}") long analysisTimeoutMs,
                               @Value("${eagle.ai.v2.harness-enabled:true}") boolean harnessEnabled,
                               @Value("${eagle.ai.v2.on-demand-report-enabled:true}") boolean onDemandReportEnabled,
                               @Value("${eagle.ai.v2.snapshot-reuse-enabled:true}") boolean snapshotReuseEnabled,
                               @Value("${eagle.ai.v2.harness-canary-percent:100}") int harnessCanaryPercent) {
        this.agent = agent;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.evidenceService = evidenceService;
        this.conditionalGate = conditionalGate;
        this.legacyEngine = legacyEngine;
        this.fallbackV2Engine = fallbackV2Engine;
        this.snapshotStore = snapshotStore;
        this.onDemandReportPort = onDemandReportPort;
        this.remoteAnalyticsPort = remoteAnalyticsPort;
        this.objectMapper = objectMapper;
        this.analysisTimeoutMs = Math.max(2000L, analysisTimeoutMs);
        this.harnessEnabled = harnessEnabled;
        this.onDemandReportEnabled = onDemandReportEnabled;
        this.snapshotReuseEnabled = snapshotReuseEnabled;
        this.harnessCanaryPercent = Math.max(0, Math.min(100, harnessCanaryPercent));
    }

    @Override
    public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request,
                                          AiRunContext context,
                                          AiExecutionState state) {
        if (!harnessEnabled || !inHarnessCanary(request.sessionId())) {
            return fallbackV2Engine.answer(request, context, state);
        }
        AiV2Models.PinnedRoute route = request.pinnedRoute();
        if (route == null || !route.pinnedContext()) {
            return legacyEngine.answer(request, context, state);
        }
        return AiDatasetScope.withDataset(route.datasetKey(), () -> runHarness(request, route, context, state));
    }

    private boolean inHarnessCanary(String sessionId) {
        if (harnessCanaryPercent >= 100 || sessionId == null || sessionId.isBlank()) {
            return harnessCanaryPercent > 0;
        }
        if (harnessCanaryPercent <= 0) {
            return false;
        }
        int bucket = Math.floorMod(sessionId.hashCode(), 100);
        return bucket < harnessCanaryPercent;
    }

    private AiV2Models.EngineAnswer runHarness(AiV2Models.EngineRequest request,
                                               AiV2Models.PinnedRoute route,
                                               AiRunContext context,
                                               AiExecutionState state) {
        RoutePlan plan = request.routePlan();
        if (plan == null) {
            boolean fallbackReportIntent = RoutePlanPlanner.isReportIntent(request.question());
            ExecutionBudget budget = new ExecutionBudget(context, 2, 2);
            plan = RoutePlanPlanner.plan(route, budget, fallbackReportIntent);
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

        if (reportIntent) {
            return runOnDemandReportBranch(request, route, plan, g3, rawToolbox, registry, context, state);
        }

        switch (plan.mode()) {
            case T1_DIRECT -> executeT1Direct(g3, rawToolbox);
            case T2_SINGLE_EXPERT -> executeT2SingleExpert(request, route, plan, g3, rawToolbox, context, state);
            case T3_MULTI_EXPERT -> executeT3MultiExpert(request, route, plan, g3, rawToolbox, context, state);
        }

        boolean conditional = route.intent() != null && route.intent().conditional();
        if (conditional && state.trendCompleted() && !hasT002Outcome(state)) {
            reconcileMissingT002(state);
        }
        if (!state.hasAnyTrustedFact() && state.usable()) {
            executeDeterministicFallback(route, g3, rawToolbox, state);
        }

        AiV2Models.EngineAnswer answer = buildEngineAnswer(route, plan, registry, state,
                "harness-" + plan.mode().name().toLowerCase(Locale.ROOT), null);
        // AnalysisSnapshot 不在此处写入：仅在外层 AiExecutionKernel 完成 G4 五道校验且通过后再持久化
        return answer;
    }

    /** T1 极速直查：Java 经 G3 直接取 L6 权威指标，不启动任何 Subagent 模型调用。 */
    private void executeT1Direct(G3ToolSecurityMiddleware g3, V2L6Toolbox rawToolbox) {
        g3.invokeDelegate(ExpertRole.DATA_AGENT, "summarize_metrics", rawToolbox::summarizeMetrics);
    }

    /** T2 单专家委派：严格挂载该专家专属子工具集。 */
    private void executeT2SingleExpert(AiV2Models.EngineRequest request,
                                       AiV2Models.PinnedRoute route,
                                       RoutePlan plan,
                                       G3ToolSecurityMiddleware g3,
                                       V2L6Toolbox rawToolbox,
                                       AiRunContext context,
                                       AiExecutionState state) {
        ExpertRole role = plan.allowedExperts().stream().findFirst().orElse(ExpertRole.DATA_AGENT);
        boolean invoked = false;
        if (agent != null && agent.ready() && canInvokeModel(context, state) && plan.budget().tryEnterDepth()) {
            try {
                invoked = invokeSpecialist(role, request.question(), route, plan, g3, rawToolbox, context, state);
            } finally {
                plan.budget().exitDepth();
            }
        }
        if (!invoked || !state.hasAnyTrustedFact()) {
            executeDeterministicFallback(route, g3, rawToolbox, state);
        }
    }

    /** T3 多专家深度协同：DataAgent（趋势/指标） → 条件放行 EvidenceAgent/InspectionAgent 共享黑板。 */
    private void executeT3MultiExpert(AiV2Models.EngineRequest request,
                                     AiV2Models.PinnedRoute route,
                                     RoutePlan plan,
                                     G3ToolSecurityMiddleware g3,
                                     V2L6Toolbox rawToolbox,
                                     AiRunContext context,
                                     AiExecutionState state) {
        boolean conditional = route.intent() != null && route.intent().conditional();
        String q = request.question() == null ? "" : request.question();
        // 阶段 A：DataAgent 先执行指标与趋势判定
        g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend", () -> rawToolbox.getTrend("day"));

        boolean allowEvidence = !conditional
                || (state.trendPolicyVerdict() != null
                && state.trendPolicyVerdict().verdict() == MetricPolicy.Verdict.TRUE);

        // 阶段 B：若需要深挖原因或风险，协调 EvidenceAgent；仅当显式涉及排行/对比且剩余预算充足时才查 product_ranking
        if (allowEvidence && state.usable()) {
            g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                    () -> rawToolbox.getNegativeReasons(5));
            boolean needsRanking = q.contains("排行") || q.contains("排名") || q.contains("对比") || q.contains("最差");
            if (needsRanking && state.usable() && plan.budget().remainingToolCalls() > 0) {
                g3.invokeDelegate(ExpertRole.INSPECTION_AGENT, "product_ranking",
                        () -> rawToolbox.productRanking(5));
            }
        } else if (conditional) {
            reconcileMissingT002(state);
        }

        // 若配置了大模型且还有预算，基于 ResultRegistry 已有可信事实组织最终叙述（避免无谓重复调用工具）
        if (agent != null && agent.ready() && canInvokeModel(context, state) && plan.budget().tryEnterDepth()) {
            try {
                String groundedQuestion = request.question();
                if (state.hasAnyTrustedFact()) {
                    groundedQuestion = groundedQuestion + "\n\n[已通过 G3 校验的权威统计与证据汇总，请直接整合并调用 finalize_answer 提交，无需重复查询工具]: "
                            + buildDeterministicSummary(route, state, state.trustedMetrics());
                }
                invokeSpecialist(ExpertRole.DATA_AGENT, groundedQuestion, route, plan, g3, rawToolbox, context, state);
            } finally {
                plan.budget().exitDepth();
            }
        }
    }

    /** B1~B6 按需生成日报/专项报告分支：先做严格同范围复用与补查，仅产出候选报告命令交外层 G4 验收，不在 Harness 内落库。 */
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

        // B3/B4：无同范围同版本快照或开关关闭时，必须在预算内重查 Analytics（不得回退旧快照）
        boolean reQueried = !sameScopeAndVersion || prevFindings.isEmpty() || state.trustedMetrics().isEmpty();
        if (reQueried) {
            g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend", () -> rawToolbox.getTrend("day"));
            if (state.usable()) {
                g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                        () -> rawToolbox.getNegativeReasons(5));
            }
            if (state.trustedMetrics().isEmpty()) {
                return new AiV2Models.EngineAnswer(
                        AiV2Models.NarrativeDraft.of("底层 Analytics 查询失败或预算不足，无法基于可信指标生成日报，请重试。",
                                "harness-analytics-failed"),
                        "harness-analytics-failed",
                        "FAILED",
                        Map.of("answerText", "底层 Analytics 查询失败或预算不足，无法基于可信指标生成日报，请重试。", "status", "FAILED"),
                        Set.of(),
                        List.of(),
                        Map.of(),
                        List.of(),
                        Set.of(),
                        List.of(),
                        List.of("ANALYTICS_QUERY_FAILED"),
                        route.metricContractVersion(),
                        null,
                        "ANALYTICS_QUERY_FAILED",
                        route.startDate(),
                        route.endDate());
            }
            reusedAnalysisSnapId = null;
        } else if (RoutePlanPlanner.needsSupplementalEvidence(state) && state.usable()) {
            g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                    () -> rawToolbox.getNegativeReasons(5));
            if (state.sourceDataVersion() != null && !Objects.equals(probedDataVersion, state.sourceDataVersion())) {
                reusedAnalysisSnapId = null;
            }
        }

        // B5：Report Skill 组织候选报告结构（暂不直接落库；由外层 AiExecutionKernel G4 通过后再冻结 Analytics 快照与写操作）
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

    private boolean invokeSpecialist(ExpertRole role,
                                     String question,
                                     AiV2Models.PinnedRoute route,
                                     RoutePlan plan,
                                     G3ToolSecurityMiddleware g3,
                                     V2L6Toolbox rawToolbox,
                                     AiRunContext context,
                                     AiExecutionState state) {
        Toolkit toolkit = new Toolkit();
        String template;
        switch (role) {
            case EVIDENCE_AGENT -> {
                toolkit.registerTool(new EvidenceExpertToolbox(g3, rawToolbox, objectMapper));
                template = EVIDENCE_PROMPT;
            }
            case INSPECTION_AGENT -> {
                toolkit.registerTool(new InspectionExpertToolbox(g3, rawToolbox, objectMapper));
                template = INSPECTION_PROMPT;
            }
            default -> {
                toolkit.registerTool(new DataExpertToolbox(g3, rawToolbox, objectMapper));
                template = DATA_PROMPT;
            }
        }
        String prompt = template
                .replace("%DATASET%", String.valueOf(route.datasetKey()))
                .replace("%SKUS%", String.valueOf(route.skus()))
                .replace("%FROM%", String.valueOf(route.startDate()))
                .replace("%TO%", String.valueOf(route.endDate()));
        G3AgentScopeMiddleware middleware = new G3AgentScopeMiddleware(plan, role, state);
        try {
            return agent.callAgent("voicemind-" + role.name().toLowerCase(Locale.ROOT),
                    prompt, question, toolkit, middleware, context,
                    Math.min(analysisTimeoutMs, Math.max(1000L, g3.session().state().remainingMillis())));
        } catch (RuntimeException e) {
            log.warn("harness specialist {} failed requestId={} msg={}", role, context.requestId(), e.getMessage());
            return false;
        }
    }

    private void executeDeterministicFallback(AiV2Models.PinnedRoute route,
                                              G3ToolSecurityMiddleware g3,
                                              V2L6Toolbox toolbox,
                                              AiExecutionState state) {
        String task = route.intent() == null || route.intent().task() == null
                ? "OVERVIEW" : route.intent().task().toUpperCase(Locale.ROOT);
        boolean conditional = route.intent() != null && route.intent().conditional();
        switch (task) {
            case "TREND_THEN_REASONS" -> {
                g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend", () -> toolbox.getTrend("day"));
                if (!conditional || (state.trendPolicyVerdict() != null
                        && state.trendPolicyVerdict().verdict() == MetricPolicy.Verdict.TRUE)) {
                    g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                            () -> toolbox.getNegativeReasons(5));
                } else {
                    reconcileMissingT002(state);
                }
            }
            case "TREND" -> g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend",
                    () -> toolbox.getTrend("day"));
            case "NEGATIVE_REASON", "ALERT_FOLLOW" -> g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT,
                    "get_negative_reasons", () -> toolbox.getNegativeReasons(5));
            case "COMPARISON" -> g3.invokeDelegate(ExpertRole.DATA_AGENT, "compare_periods",
                    toolbox::comparePeriods);
            case "RANKING" -> g3.invokeDelegate(ExpertRole.DATA_AGENT, "product_ranking",
                    () -> toolbox.productRanking(5));
            case "COMMENT_LIST" -> g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "search_reviews",
                    () -> toolbox.searchReviews(null, null, 5));
            default -> g3.invokeDelegate(ExpertRole.DATA_AGENT, "summarize_metrics",
                    toolbox::summarizeMetrics);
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
        answerBody.put("status", draft != null && draft.get("status") != null ? draft.get("status") : "OK");
        answerBody.put("metrics", metrics);
        answerBody.put("tags", state.negativeTags());
        answerBody.put("ranking", state.rankingRows());
        answerBody.put("quotes", state.evidenceRows());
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
                state.evidenceIds(),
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

    private String buildDeterministicSummary(AiV2Models.PinnedRoute route, AiExecutionState state,
                                             Map<String, Object> metrics) {
        StringBuilder sb = new StringBuilder();
        sb.append("范围 ").append(route.startDate()).append(" ~ ").append(route.endDate())
                .append("（商品 ").append(String.join(",", route.skus())).append("）：");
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
        return !context.cancelled()
                && context.modelRemainingMillis() > 0
                && context.requestRemainingMillis() > 0
                && context.modelCalls() < context.maxModelCalls();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> decodeMap(String json) {
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of("raw", String.valueOf(json));
        }
    }
}
