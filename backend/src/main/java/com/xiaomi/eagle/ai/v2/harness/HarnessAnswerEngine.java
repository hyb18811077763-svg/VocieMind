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
    private final ObjectMapper objectMapper;
    private final long analysisTimeoutMs;
    private final boolean harnessEnabled;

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
                               ObjectMapper objectMapper,
                               @Value("${eagle.ai.migrated-chat.analysis-timeout-ms:16000}") long analysisTimeoutMs,
                               @Value("${eagle.ai.v2.harness-enabled:true}") boolean harnessEnabled) {
        this.agent = agent;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.evidenceService = evidenceService;
        this.conditionalGate = conditionalGate;
        this.legacyEngine = legacyEngine;
        this.fallbackV2Engine = fallbackV2Engine;
        this.snapshotStore = snapshotStore;
        this.onDemandReportPort = onDemandReportPort;
        this.objectMapper = objectMapper;
        this.analysisTimeoutMs = Math.max(2000L, analysisTimeoutMs);
        this.harnessEnabled = harnessEnabled;
    }

    @Override
    public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request,
                                          AiRunContext context,
                                          AiExecutionState state) {
        if (!harnessEnabled) {
            return fallbackV2Engine.answer(request, context, state);
        }
        AiV2Models.PinnedRoute route = request.pinnedRoute();
        if (route == null || !route.pinnedContext()) {
            return legacyEngine.answer(request, context, state);
        }
        return AiDatasetScope.withDataset(route.datasetKey(), () -> runHarness(request, route, context, state));
    }

    private AiV2Models.EngineAnswer runHarness(AiV2Models.EngineRequest request,
                                               AiV2Models.PinnedRoute route,
                                               AiRunContext context,
                                               AiExecutionState state) {
        boolean reportIntent = RoutePlanPlanner.isReportIntent(request.question());
        ExecutionBudget budget = new ExecutionBudget(context, 2, 2);
        RoutePlan plan = RoutePlanPlanner.plan(route, budget, reportIntent);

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

        // 会话级 AnalysisSnapshot 落库，供后续 B3 按需生成日报复用
        if (snapshotStore != null && state.hasAnyTrustedFact()) {
            com.xiaomi.eagle.ai.v2.AiRequestRecord snapRec = new com.xiaomi.eagle.ai.v2.AiRequestRecord();
            snapRec.setSessionId(request.sessionId());
            snapRec.setRequestId(request.requestId());
            snapRec.setOwnerHash(request.ownerHash());
            snapshotStore.save(snapRec, route, state, registry, answer.narrative().conclusion());
        }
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
                invoked = invokeSpecialist(role, request.question(), route, g3, rawToolbox, context);
            } finally {
                plan.budget().exitDepth();
            }
        }
        if (!invoked || !state.hasAnyTrustedFact()) {
            executeDeterministicFallback(route, g3, rawToolbox, state);
        }
    }

    /** T3 多专家深度协同：DataAgent（趋势/指标） → 条件放行 EvidenceAgent + InspectionAgent 共享黑板。 */
    private void executeT3MultiExpert(AiV2Models.EngineRequest request,
                                     AiV2Models.PinnedRoute route,
                                     RoutePlan plan,
                                     G3ToolSecurityMiddleware g3,
                                     V2L6Toolbox rawToolbox,
                                     AiRunContext context,
                                     AiExecutionState state) {
        boolean conditional = route.intent() != null && route.intent().conditional();
        // 阶段 A：DataAgent 先执行指标与趋势判定
        g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend", () -> rawToolbox.getTrend("day"));

        boolean allowEvidence = !conditional
                || (state.trendPolicyVerdict() != null
                && state.trendPolicyVerdict().verdict() == MetricPolicy.Verdict.TRUE);

        // 阶段 B：若需要深挖原因或风险，协调 EvidenceAgent / InspectionAgent
        if (allowEvidence && state.usable()) {
            g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                    () -> rawToolbox.getNegativeReasons(5));
            if (state.usable() && plan.budget().remainingToolCalls() > 0) {
                g3.invokeDelegate(ExpertRole.INSPECTION_AGENT, "product_ranking",
                        () -> rawToolbox.productRanking(5));
            }
        } else if (conditional) {
            reconcileMissingT002(state);
        }

        // 若配置了大模型且还有预算，请专家基于 ResultRegistry 组织最终叙述
        if (agent != null && agent.ready() && canInvokeModel(context, state) && plan.budget().tryEnterDepth()) {
            try {
                invokeSpecialist(ExpertRole.DATA_AGENT, request.question(), route, g3, rawToolbox, context);
            } finally {
                plan.budget().exitDepth();
            }
        }
    }

    /** B1~B6 按需生成日报/专项报告分支。 */
    private AiV2Models.EngineAnswer runOnDemandReportBranch(AiV2Models.EngineRequest request,
                                                            AiV2Models.PinnedRoute route,
                                                            RoutePlan plan,
                                                            G3ToolSecurityMiddleware g3,
                                                            V2L6Toolbox rawToolbox,
                                                            ResultRegistry registry,
                                                            AiRunContext context,
                                                            AiExecutionState state) {
        Optional<AnalysisSnapshotEntity> cachedSnap = snapshotStore == null
                ? Optional.empty()
                : snapshotStore.latestForSession(request.ownerHash(), request.sessionId());
        Map<String, Object> prevFindings = (snapshotStore == null || cachedSnap.isEmpty())
                ? Map.of() : snapshotStore.readFindings(cachedSnap.get());

        boolean sameScope = cachedSnap.isPresent()
                && route.datasetKey() != null
                && route.datasetKey().equals(cachedSnap.get().getDatasetKey());

        // B3/B4：若无同范围快照或缺乏证据/趋势，通过 G3 增量补查（对应“回到 T2/T3 做少量补查”）
        if (!sameScope || prevFindings.isEmpty()) {
            g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend", () -> rawToolbox.getTrend("day"));
            if (state.usable()) {
                g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                        () -> rawToolbox.getNegativeReasons(5));
            }
        } else if (RoutePlanPlanner.needsSupplementalEvidence(state)) {
            @SuppressWarnings("unchecked")
            List<Object> prevEv = prevFindings.get("evidenceIds") instanceof List<?> l ? (List<Object>) l : List.of();
            if (prevEv.isEmpty() && state.usable()) {
                g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                        () -> rawToolbox.getNegativeReasons(5));
            }
        }

        // B5：Report Skill 组织报告结构
        String dataSnapId = cachedSnap.map(AnalysisSnapshotEntity::getDataSnapshotId)
                .orElse(cachedSnap.map(AnalysisSnapshotEntity::getId).orElse(null));
        ReportContractDtos.OnDemandReportRequest reportReq = ReportSkillComposer.compose(
                "ondemand:" + request.sessionId() + ":" + request.requestId(),
                request.sessionId(),
                request.requestId(),
                request.ownerHash(),
                route,
                state,
                sameScope ? prevFindings : Map.of(),
                dataSnapId,
                null);

        // B6：ActionAgent 经 G3 写校验后调用 ReportService 保存
        ActionExpertToolbox actionBox = new ActionExpertToolbox(g3, onDemandReportPort);
        ReportContractDtos.OnDemandReportResponse saved = null;
        if (onDemandReportPort != null) {
            actionBox.saveOnDemandReport(reportReq.idempotencyKey(), reportReq.headline());
            saved = actionBox.executeSave(reportReq);
        }

        if (state.trustedMetrics().isEmpty() && reportReq.metrics() != null && !reportReq.metrics().isEmpty()) {
            state.putTrustedMetrics(reportReq.metrics());
        }
        state.markTaskExecuted("ON_DEMAND_REPORT");

        Map<String, Object> reportExtra = new LinkedHashMap<>();
        if (saved != null) {
            reportExtra.put("reportId", saved.recordId());
            reportExtra.put("versionId", saved.versionId());
            reportExtra.put("versionNo", saved.versionNo());
            reportExtra.put("reportType", saved.reportType());
            reportExtra.put("mode", saved.mode());
            reportExtra.put("reportUrl", "/#/reports?versionId=" + saved.versionId());
        }
        return buildEngineAnswer(route, plan, registry, state, "harness-on-demand-report", reportExtra);
    }

    private boolean invokeSpecialist(ExpertRole role,
                                     String question,
                                     AiV2Models.PinnedRoute route,
                                     G3ToolSecurityMiddleware g3,
                                     V2L6Toolbox rawToolbox,
                                     AiRunContext context) {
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
        try {
            return agent.callAgent("voicemind-" + role.name().toLowerCase(Locale.ROOT),
                    prompt, question, toolkit, context,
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
        String resultVersion = state.primaryComputation() == null ? null
                : state.primaryComputation().snapshot().resultVersion();

        String text;
        if (generatedReport != null && !generatedReport.isEmpty()) {
            text = "已为您基于本次可信分析快照生成并保存日报（版本 #" + generatedReport.get("versionId")
                    + "，模式 " + generatedReport.get("mode") + "），可前往报告中心查看与预览 PDF。";
        } else if (draft != null && draft.get("answer") != null) {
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
