package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * G2 RoutePlan 构建与 T1/T2/T3 分级规则：
 * - 简单确定性指标/单日概览 -> T1_DIRECT（0 Subagent 模型调用）
 * - 单一专业维度（趋势/差评原因/排行/对比/评论） -> T2_SINGLE_EXPERT
 * - 条件联合归因（TREND_THEN_REASONS）或多角度深度研判 -> T3_MULTI_EXPERT
 * - 按需生成日报 -> 开放 ACTION_AGENT 与写权限
 */
public final class RoutePlanPlanner {

    private static final Set<String> DATA_TOOLS = Set.of(
            "summarize_metrics", "get_trend", "compare_periods", "product_ranking", "finalize_answer");
    private static final Set<String> EVIDENCE_TOOLS = Set.of(
            "get_negative_reasons", "search_reviews", "review_detail", "finalize_answer");
    private static final Set<String> INSPECTION_TOOLS = Set.of(
            "get_trend", "product_ranking", "get_negative_reasons", "finalize_answer");
    private static final Set<String> ACTION_TOOLS = Set.of(
            "save_on_demand_report", "finalize_answer");

    private RoutePlanPlanner() {
    }

    public static RoutePlan plan(AiV2Models.PinnedRoute pinned,
                                 ExecutionBudget budget,
                                 boolean onDemandReportIntent) {
        String task = pinned.intent() == null || pinned.intent().task() == null
                ? "OVERVIEW" : pinned.intent().task().trim().toUpperCase(Locale.ROOT);
        String question = pinned.intent() == null ? "" : pinned.intent().question();

        if (onDemandReportIntent) {
            Set<ExpertRole> experts = Set.of(ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT, ExpertRole.ACTION_AGENT);
            Set<String> tools = new LinkedHashSet<>();
            tools.addAll(DATA_TOOLS);
            tools.addAll(EVIDENCE_TOOLS);
            tools.addAll(ACTION_TOOLS);
            return new RoutePlan(1, ExecutionMode.T2_SINGLE_EXPERT, experts, tools,
                    true, true, pinned, budget, "G2_APPROVED_ON_DEMAND_REPORT");
        }

        if ("TREND_THEN_REASONS".equals(task) || isComplexInvestigation(question)) {
            Set<ExpertRole> experts = Set.of(
                    ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT, ExpertRole.INSPECTION_AGENT);
            Set<String> tools = new LinkedHashSet<>();
            tools.addAll(DATA_TOOLS);
            tools.addAll(EVIDENCE_TOOLS);
            tools.addAll(INSPECTION_TOOLS);
            return new RoutePlan(1, ExecutionMode.T3_MULTI_EXPERT, experts, tools,
                    false, false, pinned, budget, "G2_APPROVED_T3_MULTI_EXPERT");
        }

        if ("OVERVIEW".equals(task) && isSimpleDirectQuestion(question)) {
            return new RoutePlan(1, ExecutionMode.T1_DIRECT, Set.of(ExpertRole.DATA_AGENT),
                    DATA_TOOLS, false, false, pinned, budget, "G2_APPROVED_T1_DIRECT");
        }

        ExpertRole single = switch (task) {
            case "NEGATIVE_REASON", "COMMENT_LIST" -> ExpertRole.EVIDENCE_AGENT;
            case "ALERT_FOLLOW" -> ExpertRole.INSPECTION_AGENT;
            default -> ExpertRole.DATA_AGENT;
        };
        Set<String> tools = switch (single) {
            case EVIDENCE_AGENT -> EVIDENCE_TOOLS;
            case INSPECTION_AGENT -> INSPECTION_TOOLS;
            case ACTION_AGENT -> ACTION_TOOLS;
            case DATA_AGENT -> DATA_TOOLS;
        };
        return new RoutePlan(1, ExecutionMode.T2_SINGLE_EXPERT, Set.of(single), tools,
                false, false, pinned, budget, "G2_APPROVED_T2_" + single.name());
    }

    public static boolean isReportIntent(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        String q = question.trim();
        return (q.contains("生成") || q.contains("输出") || q.contains("导出") || q.contains("保存"))
                && (q.contains("日报") || q.contains("专项报告") || q.contains("分析报告"));
    }

    private static boolean isSimpleDirectQuestion(String question) {
        if (question == null || question.isBlank()) {
            return true;
        }
        return !question.contains("原因") && !question.contains("为什么")
                && !question.contains("原话") && !question.contains("诉求")
                && !question.contains("对比") && !question.contains("趋势")
                && !question.contains("风险") && !question.contains("建议");
    }

    private static boolean isComplexInvestigation(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        boolean hasReason = question.contains("原因") || question.contains("归因") || question.contains("排查");
        boolean hasRiskOrTrend = question.contains("趋势") || question.contains("上涨")
                || question.contains("风险") || question.contains("异常");
        return hasReason && hasRiskOrTrend;
    }

    public static boolean needsSupplementalEvidence(AiExecutionState state) {
        return state.evidenceIds().isEmpty() || state.negativeTags().isEmpty();
    }
}
