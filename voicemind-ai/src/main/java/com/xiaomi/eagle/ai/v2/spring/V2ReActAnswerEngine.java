package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDatasetScope;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.query.EvidenceService;
import io.agentscope.core.tool.Toolkit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 第七层 V2 · 单个 ReActAgent 问答引擎（直连第六层服务）。
 *
 * <p>分工：
 * <ul>
 *   <li>当 G2 已冻结 {@link AiV2Models.PinnedRoute#pinnedContext()} 时，由单一 AgentScope ReActAgent
 *       绑定 {@link V2L6Toolbox}（7 个轻量 Java Tools）直接调用 L6 {@link MetricService}/{@link EvidenceService}，
 *       条件任务 T002 受 G3 实时前置门禁控制；</li>
 *   <li>无模型 Key 或模型调用失败时，用 {@link V2L6Toolbox} 进行确定性 L6 取数并生成基础结论，绝不回落旧口径；</li>
 *   <li>无商品冻结上下文（如全盘/泛问）委托给既有 {@link LegacyAiAnswerEngine}，由 G4 统一降级与标注。</li>
 * </ul>
 */
@Slf4j
@Component
public class V2ReActAnswerEngine implements AiAnswerEngine {

    private static final String ANALYST_PROMPT = """
            你是小米 VoiceMind 客户之声 AI 分析师。你的唯一数据来源是已注入不可变 QueryContext 的 Java 工具。
            当前冻结范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%，任务=%TASK%，条件触发=%CONDITIONAL%。

            执行纪律：
            1. 所有数字必须直接引用工具返回的 L6 指标，严禁自造数字或推算百分比。
            2. 若「条件触发=true」：必须先调用 get_trend（T001），仅当 T001 返回 policyVerdict=TRUE 时才调用 get_negative_reasons（T002）；若为 FALSE 或 UNDETERMINED，不得臆测原因，须如实说明。
            3. 独立任务不限制调用顺序，但总工具调用上限为 %MAX_TOOLS% 次。
            4. 收集完数据后必须调用 finalize_answer 提交最终分析，否则本次分析无效。
            """;

    private final MigratedChatAgent agent;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final EvidenceService evidenceService;
    private final ConditionalTriggerGate conditionalGate;
    private final LegacyAiAnswerEngine legacyEngine;
    private final ObjectMapper objectMapper;
    private final long analysisTimeoutMs;

    @org.springframework.beans.factory.annotation.Autowired
    public V2ReActAnswerEngine(MigratedChatAgent agent, MetricService metricService,
                               MetricPolicy metricPolicy, EvidenceService evidenceService,
                               ConditionalTriggerGate conditionalGate,
                               LegacyAiAnswerEngine legacyEngine, ObjectMapper objectMapper,
                               @Value("${eagle.ai.migrated-chat.analysis-timeout-ms:16000}") long analysisTimeoutMs) {
        this.agent = agent;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.evidenceService = evidenceService;
        this.conditionalGate = conditionalGate;
        this.legacyEngine = legacyEngine;
        this.objectMapper = objectMapper;
        this.analysisTimeoutMs = Math.max(2000L, analysisTimeoutMs);
    }

    @Override
    public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request, AiRunContext context,
                                          AiExecutionState state) {
        AiV2Models.PinnedRoute route = request.pinnedRoute();
        if (route == null || !route.pinnedContext()) {
            return legacyEngine.answer(request, context, state);
        }
        return AiDatasetScope.withDataset(route.datasetKey(), () -> runPinned(request, route, context, state));
    }

    private AiV2Models.EngineAnswer runPinned(AiV2Models.EngineRequest request, AiV2Models.PinnedRoute route,
                                              AiRunContext context, AiExecutionState state) {
        V2ToolSession session = new V2ToolSession(route, context, state, objectMapper);
        V2L6Toolbox toolbox = new V2L6Toolbox(session, metricService, metricPolicy, evidenceService, conditionalGate);

        String task = route.intent() == null ? "OVERVIEW" : route.intent().task();
        boolean conditional = route.intent() != null && route.intent().conditional();
        boolean modelUsed = false;

        if (agent != null && agent.ready() && canInvokeModel(context, state)) {
            modelUsed = true;
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(toolbox);
            String prompt = ANALYST_PROMPT
                    .replace("%DATASET%", String.valueOf(route.datasetKey()))
                    .replace("%SKUS%", String.valueOf(route.skus()))
                    .replace("%FROM%", String.valueOf(route.startDate()))
                    .replace("%TO%", String.valueOf(route.endDate()))
                    .replace("%TASK%", task)
                    .replace("%CONDITIONAL%", String.valueOf(conditional))
                    .replace("%MAX_TOOLS%", String.valueOf(state.maxToolCalls()));
            try {
                agent.callAgent("eagle-v2-analyst", prompt, request.question(), toolkit, context,
                        Math.min(analysisTimeoutMs, Math.max(1000L, state.remainingMillis())));
            } catch (RuntimeException e) {
                log.warn("ai.v2 react agent failed requestId={} type={}", request.requestId(),
                        e.getClass().getSimpleName());
            }
        }

        // 条件任务收敛：如果 T001 已完成但 T002 还没落状态，补充记录三态结果
        if (conditional && state.trendCompleted() && !hasT002Outcome(state)) {
            reconcileMissingT002(state);
        }

        // 兜底确定性 L6 取数（模型未配置或未产出任何事实时）
        if (!state.hasAnyTrustedFact() && state.usable()) {
            executeDeterministicL6(task, conditional, toolbox, state);
        }

        return buildEngineAnswer(route, state, modelUsed ? "v2-react-l6" : "l6-deterministic");
    }

    private void executeDeterministicL6(String task, boolean conditional, V2L6Toolbox toolbox,
                                        AiExecutionState state) {
        String normalized = task == null ? "OVERVIEW" : task.toUpperCase(Locale.ROOT);
        switch (normalized) {
            case "TREND_THEN_REASONS" -> {
                toolbox.getTrend("day");
                if (conditional && state.trendPolicyVerdict() != null) {
                    if (state.trendPolicyVerdict().verdict() == MetricPolicy.Verdict.TRUE) {
                        toolbox.getNegativeReasons(5);
                    } else {
                        reconcileMissingT002(state);
                    }
                } else {
                    toolbox.getNegativeReasons(5);
                }
            }
            case "TREND" -> toolbox.getTrend("day");
            case "NEGATIVE_REASON", "ALERT_FOLLOW" -> toolbox.getNegativeReasons(5);
            case "COMPARISON" -> toolbox.comparePeriods();
            case "RANKING" -> toolbox.productRanking(5);
            case "COMMENT_LIST" -> toolbox.searchReviews(null, null, 5);
            default -> toolbox.summarizeMetrics();
        }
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

    private AiV2Models.EngineAnswer buildEngineAnswer(AiV2Models.PinnedRoute route,
                                                      AiExecutionState state,
                                                      String provider) {
        Map<String, Object> draft = state.finalizedDraft();
        Map<String, Object> metrics = new LinkedHashMap<>(state.trustedMetrics());
        String resultVersion = state.primaryComputation() == null ? null
                : state.primaryComputation().snapshot().resultVersion();

        String text = draft != null && draft.get("answer") != null
                ? String.valueOf(draft.get("answer")) : buildDeterministicSummary(route, state, metrics);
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
        answerBody.put("status", draft != null && draft.get("status") != null ? draft.get("status") : "OK");
        answerBody.put("metrics", metrics);
        answerBody.put("tags", state.negativeTags());
        answerBody.put("ranking", state.rankingRows());
        answerBody.put("quotes", state.evidenceRows());
        answerBody.put("charts", state.chartSeries());
        answerBody.put("resultVersion", resultVersion);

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
}
