package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * G2 RoutePlan 构建：Java 只判定确定性 T1，其余统一 Harness：
 * - 意图/商品/时间/数据集/口径明确且固定工具能完整回答 -> T1_DIRECT（0 Subagent 模型调用）
 * - 其余获授权分析 -> HARNESS（由主控按问题与中间结果选择数据/证据/巡检专家）
 * - 按需生成日报先给只读计划，发布前由 G2 重验并追加写权限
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
        return plan(pinned, budget, onDemandReportIntent, false);
    }

    /**
     * @param legacyPlanning true 时恢复旧 T2/T3 规划策略，仅用于灰度回退；
     *                       历史记录读取不受该开关影响。
     */
    public static RoutePlan plan(AiV2Models.PinnedRoute pinned,
                                 ExecutionBudget budget,
                                 boolean onDemandReportIntent,
                                 boolean legacyPlanning) {
        if (legacyPlanning) {
            return planLegacy(pinned, budget, onDemandReportIntent);
        }
        String task = pinned.intent() == null || pinned.intent().task() == null
                ? "OVERVIEW" : pinned.intent().task().trim().toUpperCase(Locale.ROOT);
        String question = pinned.intent() == null ? "" : pinned.intent().question();

        // ① 按需生成报告：显式发起、只读计划；正式发布权限由 G4 验收后由 G2 追加。
        if (onDemandReportIntent) {
            Set<ExpertRole> experts = Set.of(
                    ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT, ExpertRole.ACTION_AGENT);
            Set<String> tools = new LinkedHashSet<>();
            tools.addAll(DATA_TOOLS);
            tools.addAll(EVIDENCE_TOOLS);
            tools.addAll(ACTION_TOOLS);
            return new RoutePlan(1, ExecutionMode.HARNESS, experts, tools,
                    false, true, pinned, budget.withReserve(1, 1), "G2_APPROVED_ON_DEMAND_REPORT_READ");
        }

        // ② Java 只判定确定性直查：意图、商品、时间、数据集、口径都明确，且固定工具足以完整回答。
        if (isDeterministicDirect(pinned, task, question)) {
            return new RoutePlan(1, ExecutionMode.T1_DIRECT, Set.of(ExpertRole.DATA_AGENT),
                    DATA_TOOLS, false, false, pinned, budget, "G2_APPROVED_T1_DIRECT");
        }

        // ③ 其余获授权的分析统一签发 Harness 计划；具体用哪些专家由主控按问题与中间结果决定。
        Set<ExpertRole> experts = new LinkedHashSet<>(Set.of(
                ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT, ExpertRole.INSPECTION_AGENT));
        Set<String> tools = new LinkedHashSet<>();
        tools.addAll(DATA_TOOLS);
        tools.addAll(EVIDENCE_TOOLS);
        tools.addAll(INSPECTION_TOOLS);
        return new RoutePlan(1, ExecutionMode.HARNESS, experts, tools,
                false, false, pinned, budget.withReserve(1, 1), "G2_APPROVED_HARNESS");
    }

    /**
     * T1 的唯一判据：意图=OVERVIEW、问题不含分析型诉求、商品/日期/数据集已冻结。
     * 缺参走补问，越权由 G2 拒绝；任何一条不满足都进入统一 Harness。
     */
    static boolean isDeterministicDirect(AiV2Models.PinnedRoute pinned, String task, String question) {
        if (pinned == null || !pinned.pinnedContext() || pinned.context() == null
                || pinned.intent() == null || question == null || question.isBlank()) {
            return false;
        }
        if (!"OVERVIEW".equals(task)) {
            return false;
        }
        if (pinned.intent().sku() == null || pinned.intent().sku().isBlank()
                || pinned.intent().startDate() == null || pinned.intent().endDate() == null
                || pinned.intent().datasetKey() == null || pinned.intent().datasetKey().isBlank()) {
            return false;
        }
        String q = question.trim();
        return !q.contains("原因") && !q.contains("为什么") && !q.contains("为何")
                && !q.contains("原话") && !q.contains("诉求") && !q.contains("评论")
                && !q.contains("对比") && !q.contains("趋势") && !q.contains("上涨")
                && !q.contains("下降") && !q.contains("风险") && !q.contains("异常")
                && !q.contains("建议") && !q.contains("排行") && !q.contains("巡检");
    }

    /** 旧规划策略：仅作回退开关使用，新增请求默认不再走这里。 */
    private static RoutePlan planLegacy(AiV2Models.PinnedRoute pinned,
                                        ExecutionBudget budget,
                                        boolean onDemandReportIntent) {
        String task = pinned.intent() == null || pinned.intent().task() == null
                ? "OVERVIEW" : pinned.intent().task().trim().toUpperCase(Locale.ROOT);
        String question = pinned.intent() == null ? "" : pinned.intent().question();
        if (onDemandReportIntent) {
            Set<String> tools = new LinkedHashSet<>();
            tools.addAll(DATA_TOOLS);
            tools.addAll(EVIDENCE_TOOLS);
            return new RoutePlan(1, ExecutionMode.T3_MULTI_EXPERT,
                    Set.of(ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT), tools,
                    false, true, pinned, budget, "G2_LEGACY_ON_DEMAND_REPORT_READ");
        }
        boolean complex = "TREND_THEN_REASONS".equals(task) || isLegacyComplex(question);
        if (complex) {
            Set<String> tools = new LinkedHashSet<>();
            tools.addAll(DATA_TOOLS);
            tools.addAll(EVIDENCE_TOOLS);
            tools.addAll(INSPECTION_TOOLS);
            return new RoutePlan(1, ExecutionMode.T3_MULTI_EXPERT,
                    Set.of(ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT, ExpertRole.INSPECTION_AGENT),
                    tools, false, false, pinned, budget, "G2_LEGACY_T3_MULTI_EXPERT");
        }
        if ("OVERVIEW".equals(task) && isLegacySimple(question)) {
            return new RoutePlan(1, ExecutionMode.T1_DIRECT, Set.of(ExpertRole.DATA_AGENT),
                    DATA_TOOLS, false, false, pinned, budget, "G2_LEGACY_T1_DIRECT");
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
                false, false, pinned, budget, "G2_LEGACY_T2_" + single.name());
    }

    private static boolean isLegacySimple(String question) {
        if (question == null || question.isBlank()) {
            return true;
        }
        return !question.contains("原因") && !question.contains("为什么")
                && !question.contains("原话") && !question.contains("诉求")
                && !question.contains("对比") && !question.contains("趋势")
                && !question.contains("风险") && !question.contains("建议");
    }

    private static boolean isLegacyComplex(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        boolean hasReason = question.contains("原因") || question.contains("归因") || question.contains("排查");
        boolean hasRiskOrTrend = question.contains("趋势") || question.contains("上涨")
                || question.contains("风险") || question.contains("异常");
        return hasReason && hasRiskOrTrend;
    }

    public static boolean isReportIntent(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        String q = question.trim();
        return (q.contains("生成") || q.contains("输出") || q.contains("导出") || q.contains("保存"))
                && (q.contains("日报") || q.contains("专项报告") || q.contains("分析报告"));
    }

    public static boolean needsSupplementalEvidence(AiExecutionState state) {
        return state.evidenceIds().isEmpty() || state.negativeTags().isEmpty();
    }
}
