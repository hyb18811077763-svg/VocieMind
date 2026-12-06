package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * InspectionAgent（舆情巡检专家）专用工具集，聚焦批量异动排行、趋势波动与风险筛查。
 */
public class InspectionExpertToolbox {

    private final G3ToolSecurityMiddleware g3;
    private final V2L6Toolbox delegate;

    public InspectionExpertToolbox(G3ToolSecurityMiddleware g3, V2L6Toolbox delegate,
                                   com.fasterxml.jackson.databind.ObjectMapper ignored) {
        this.g3 = g3;
        this.delegate = delegate;
    }

    @Tool(name = "product_ranking", description = "批量筛查各 SKU 差评率与异常排行")
    public String productRanking(@ToolParam(name = "limit", required = false, description = "筛查数量") Integer limit) {
        int topN = limit == null ? 10 : Math.max(1, Math.min(limit, 20));
        return g3.invokeDelegate(ExpertRole.INSPECTION_AGENT, "product_ranking",
                () -> delegate.productRanking(topN));
    }

    @Tool(name = "get_trend", description = "检查周期异常波动与策略判定")
    public String getTrend(@ToolParam(name = "granularity", required = false, description = "粒度") String granularity) {
        String g = granularity == null || granularity.isBlank() ? "day" : granularity;
        return g3.invokeDelegate(ExpertRole.INSPECTION_AGENT, "get_trend", () -> delegate.getTrend(g));
    }

    @Tool(name = "get_negative_reasons", description = "风险标签聚类与代表性风险评论")
    public String getNegativeReasons(@ToolParam(name = "limit", required = false, description = "Top标签") Integer limit) {
        int topN = limit == null ? 5 : Math.max(1, Math.min(limit, 10));
        return g3.invokeDelegate(ExpertRole.INSPECTION_AGENT, "get_negative_reasons",
                () -> delegate.getNegativeReasons(topN));
    }

    @Tool(name = "finalize_answer", description = "提交舆情巡检风险结论")
    public String finalizeAnswer(
            @ToolParam(name = "answer", required = true, description = "风险评估正文") String answer,
            @ToolParam(name = "conclusion", required = false, description = "风险结论") String conclusion,
            @ToolParam(name = "evidence_ids", required = false, description = "证据ID") String evidenceIds,
            @ToolParam(name = "condition_claim", required = false, description = "T002状态") String conditionClaim,
            @ToolParam(name = "status", required = false, description = "OK/PARTIAL") String status) {
        return delegate.finalizeAnswer(answer, conclusion, evidenceIds, conditionClaim, status);
    }
}
