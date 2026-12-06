package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * EvidenceAgent（评论研究专家）专用工具集，经 G3 网关隔离调用 L6 负面标签与原话证据检索。
 */
public class EvidenceExpertToolbox {

    private final G3ToolSecurityMiddleware g3;
    private final V2L6Toolbox delegate;

    public EvidenceExpertToolbox(G3ToolSecurityMiddleware g3, V2L6Toolbox delegate,
                                 com.fasterxml.jackson.databind.ObjectMapper ignored) {
        this.g3 = g3;
        this.delegate = delegate;
    }

    @Tool(name = "get_negative_reasons", description = "T002：查询负面多标签 TopN 与代表性差评证据")
    public String getNegativeReasons(@ToolParam(name = "limit", required = false, description = "Top标签数量") Integer limit) {
        int topN = limit == null ? 5 : Math.max(1, Math.min(limit, 10));
        return g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "get_negative_reasons",
                () -> delegate.getNegativeReasons(topN));
    }

    @Tool(name = "search_reviews", description = "按冻结范围检索评论原文证据")
    public String searchReviews(
            @ToolParam(name = "keyword", required = false, description = "关键词") String keyword,
            @ToolParam(name = "sentiment", required = false, description = "1好评/0中评/-1差评") Integer sentiment,
            @ToolParam(name = "limit", required = false, description = "条数上限") Integer limit) {
        int size = limit == null ? 5 : Math.max(1, Math.min(limit, 20));
        return g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "search_reviews",
                () -> delegate.searchReviews(keyword, sentiment, size));
    }

    @Tool(name = "review_detail", description = "查看本轮已检索评论详情")
    public String reviewDetail(@ToolParam(name = "reviewId", required = true, description = "评论ID") String reviewId) {
        return g3.invokeDelegate(ExpertRole.EVIDENCE_AGENT, "review_detail",
                () -> delegate.reviewDetail(reviewId));
    }

    @Tool(name = "finalize_answer", description = "提交评论研究专家结构化草稿")
    public String finalizeAnswer(
            @ToolParam(name = "answer", required = true, description = "分析正文") String answer,
            @ToolParam(name = "conclusion", required = false, description = "一句话结论") String conclusion,
            @ToolParam(name = "evidence_ids", required = false, description = "证据ID") String evidenceIds,
            @ToolParam(name = "condition_claim", required = false, description = "T002状态") String conditionClaim,
            @ToolParam(name = "status", required = false, description = "OK/PARTIAL") String status) {
        return delegate.finalizeAnswer(answer, conclusion, evidenceIds, conditionClaim, status);
    }
}
