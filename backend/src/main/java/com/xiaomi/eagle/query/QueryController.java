package com.xiaomi.eagle.query;

import com.xiaomi.eagle.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * L6 共享查询只读接口（看板 / AI / 报告复用）。
 *
 * <p>只读，所以不要求管理员口令：写闸门（{@code AdminGuard}）只保护改数据/索引的入口。
 * 数据授权在数据集层面做（{@link ProductService#requireAuthorized}），跨租户直接 403。
 *
 * <p>所有接口都返回「值 + 状态 + 分母 + 版本」，调用方禁止把非 OK 状态当 0。
 */
@Tag(name = "L6-共享查询", description = "指标 / 证据 / 专题数据（只读，统一口径与状态）")
@RestController
@RequestMapping("/api/query")
public class QueryController {

    private final QueryReadService readService;
    private final TopicSupportService topicSupportService;

    public QueryController(QueryReadService readService, TopicSupportService topicSupportService) {
        this.readService = readService;
        this.topicSupportService = topicSupportService;
    }

    @Operation(summary = "指标查询：T/C/N/K/Q 与派生比率 + 覆盖率 + 数据状态 + 图表分桶")
    @PostMapping("/metrics")
    public ApiResponse<QueryViews.MetricsResponse> metrics(@RequestBody QueryRequest request) {
        return ApiResponse.ok(readService.metrics(request));
    }

    @Operation(summary = "证据查询：同一范围 + metricId/标签，返回评论身份与结果版本")
    @PostMapping("/evidence")
    public ApiResponse<QueryViews.EvidenceResponse> evidence(@RequestBody EvidenceBody body) {
        if (body == null || body.query() == null) {
            throw new IllegalArgumentException("请求体必须包含 query");
        }
        EvidenceCriteria criteria = EvidenceCriteria.of(body.metricId(), body.tagIds(), body.sentiment(),
                body.keyword(), body.page(), body.size());
        return ApiResponse.ok(readService.evidence(body.query(), criteria));
    }

    @Operation(summary = "八项专题的数据支撑（核心/趋势/情感/质量/平台/同级/风险/就绪）")
    @PostMapping("/topics")
    public ApiResponse<QueryViews.TopicBundle> topics(@RequestBody QueryRequest request) {
        return ApiResponse.ok(topicSupportService.topics(request));
    }

    @Operation(summary = "商品解析：sku / spu / 系列 / 别名 → 标准 sku（歧义返回候选，不猜）")
    @GetMapping("/resolve")
    public ApiResponse<QueryViews.ResolveResponse> resolve(
            @RequestParam(required = false) String datasetKey,
            @RequestParam(required = false) String kind,
            @RequestParam String value) {
        return ApiResponse.ok(readService.resolve(datasetKey, kind, value));
    }

    /** 指标/证据的请求体（证据在范围之外再追加标签/情感/关键词/分页）。 */
    public record EvidenceBody(QueryRequest query, String metricId, List<Long> tagIds, Integer sentiment,
                               String keyword, Integer page, Integer size) {
    }

    /**
     * 商品不存在/歧义：把 resolution（含真实候选）放进 data，而不是只给一句话。
     * 恢复提示：可选 sku 在 data.resolution.candidates 里，选定后重新请求。
     */
    @ExceptionHandler(QueryResolutionException.class)
    public ResponseEntity<ApiResponse<QueryViews.ResolutionView>> resolution(QueryResolutionException e) {
        QueryViews.ResolutionView view = QueryViews.ResolutionView.of(e.resolution());
        ApiResponse<QueryViews.ResolutionView> body = ApiResponse.fail(e.getCode(), e.getMessage());
        body.setData(view);
        return ResponseEntity.status(e.getCode() == 404 ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT).body(body);
    }
}
