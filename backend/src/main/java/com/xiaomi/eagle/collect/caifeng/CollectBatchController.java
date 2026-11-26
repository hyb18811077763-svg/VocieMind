package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.security.AdminGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 采集层 V3 批次入口。
 *
 * <p>与旧的 {@code /api/collect/tasks} 并存：旧接口继续可用（MOCK 同步采集），
 * 新接口只做「提交 → 异步分发」，提交后立刻返回批次 ID。
 * 写入口沿用现有管理端口令闸门，未带口令直接 401/403。
 */
@Tag(name = "05-采集任务", description = "采集批次提交与进度查询（V3 异步链路）")
@RestController
@RequestMapping("/api/collect/batches")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectBatchController {

    private final CollectBatchService batchService;
    private final CollectRangePlanner rangePlanner;
    private final CollectWatermarkService watermarkService;
    private final AdminGuard adminGuard;

    @Operation(summary = "提交采集批次（异步，不等采集结果）")
    @PostMapping
    public ApiResponse<CollectBatchDtos.SubmitBatchResponse> submit(
            @RequestBody CollectBatchDtos.SubmitBatchRequest request,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "提交采集批次");
        return ApiResponse.ok(batchService.submit(request));
    }

    /**
     * 按范围提交：平台 + 商品 + 采集类型 + 日期区间，逐日补缺口。
     *
     * <p>和 {@code POST /api/collect/batches} 的区别是「幂等」：同一个区间重复提交，已覆盖、
     * 已排队、待补偿的日期全部跳过，回执里逐条给出原因。
     */
    @Operation(summary = "按范围提交采集（连续水位、逐日补缺口）")
    @PostMapping("/plan")
    public ApiResponse<CollectBatchDtos.PlanResponse> plan(
            @RequestBody CollectBatchDtos.PlanRequest request,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "按范围提交采集");
        return ApiResponse.ok(rangePlanner.plan(request, "MANUAL", operator));
    }

    @Operation(summary = "各范围连续采集水位")
    @GetMapping("/watermarks")
    public ApiResponse<java.util.List<CollectBatchDtos.WatermarkView>> watermarks() {
        return ApiResponse.ok(rangePlanner.watermarks());
    }

    @Operation(summary = "按归档证据回填历史覆盖（只认 VERIFIED 归档）")
    @PostMapping("/watermarks/rebuild")
    public ApiResponse<Integer> rebuild(@RequestParam String scopeKey,
                                        @RequestParam java.time.LocalDate from,
                                        @RequestParam java.time.LocalDate to,
                                        @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                        @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "回填历史覆盖");
        return ApiResponse.ok(watermarkService.rebuildFromEvidence(scopeKey, from, to));
    }

    @Operation(summary = "批次详情与任务进度")
    @GetMapping("/{batchId}")
    public ApiResponse<CollectBatchDtos.BatchView> view(@PathVariable Long batchId) {
        return ApiResponse.ok(batchService.view(batchId));
    }

    @Operation(summary = "批次列表")
    @GetMapping
    public ApiResponse<org.springframework.data.domain.Page<CollectBatchDtos.BatchSummary>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(batchService.page(page, size));
    }
}
