package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * DataAgent（数据分析专家）专用工具集，经 G3 网关隔离调用 L6 指标/趋势/对比/排行。
 */
public class DataExpertToolbox {

    private final G3ToolSecurityMiddleware g3;
    private final V2L6Toolbox delegate;

    public DataExpertToolbox(G3ToolSecurityMiddleware g3, V2L6Toolbox delegate,
                             com.fasterxml.jackson.databind.ObjectMapper ignored) {
        this.g3 = g3;
        this.delegate = delegate;
    }

    @Tool(name = "summarize_metrics", description = "汇总评论总量 T、已确认 C、负面 N、情感分布与 PSI")
    public String summarizeMetrics() {
        return g3.invokeDelegate(ExpertRole.DATA_AGENT, "summarize_metrics", delegate::summarizeMetrics);
    }

    @Tool(name = "get_trend", description = "T001：按冻结范围查询逐日评论量与负面趋势，并返回 MetricPolicy 三态判定")
    public String getTrend(@ToolParam(name = "granularity", required = false, description = "粒度，默认 day") String granularity) {
        String g = granularity == null || granularity.isBlank() ? "day" : granularity;
        return g3.invokeDelegate(ExpertRole.DATA_AGENT, "get_trend", () -> delegate.getTrend(g));
    }

    @Tool(name = "compare_periods", description = "对比冻结范围与上一周期的 L6 指标与差评率变化")
    public String comparePeriods() {
        return g3.invokeDelegate(ExpertRole.DATA_AGENT, "compare_periods", delegate::comparePeriods);
    }

    @Tool(name = "product_ranking", description = "按冻结范围统计各 SKU 评论量与差评率排行")
    public String productRanking(@ToolParam(name = "limit", required = false, description = "排行上限") Integer limit) {
        int topN = limit == null ? 5 : Math.max(1, Math.min(limit, 20));
        return g3.invokeDelegate(ExpertRole.DATA_AGENT, "product_ranking", () -> delegate.productRanking(topN));
    }

    @Tool(name = "finalize_answer", description = "提交数据分析专家结构化草稿")
    public String finalizeAnswer(
            @ToolParam(name = "answer", required = true, description = "分析正文") String answer,
            @ToolParam(name = "conclusion", required = false, description = "一句话结论") String conclusion,
            @ToolParam(name = "evidence_ids", required = false, description = "证据ID") String evidenceIds,
            @ToolParam(name = "condition_claim", required = false, description = "T002状态") String conditionClaim,
            @ToolParam(name = "status", required = false, description = "OK/PARTIAL") String status) {
        return delegate.finalizeAnswer(answer, conclusion, evidenceIds, conditionClaim, status);
    }
}
