package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import com.xiaomi.eagle.search.sync.ReviewSyncState;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 评论索引运维接口：状态、回填、重放、健康检查。
 *
 * <p>回填是「按游标推进」的：POST 开一次，之后由同步 worker 每拍推进一批，
 * 也可以手动 POST /step 催一批；进度与失败明细都能查到。
 */
@RestController
@RequestMapping("/api/ai/review-sync")
@RequiredArgsConstructor
public class ReviewSyncController {

    private final ReviewSyncService syncService;
    private final com.xiaomi.eagle.security.AdminGuard adminGuard;

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(syncService.status());
    }

    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "enabled", syncService.enabled(),
                "index", syncService.status().get("index"),
                "healthy", syncService.status().get("healthy"),
                "docCount", syncService.status().get("docCount"),
                "watermark", String.valueOf(syncService.status().get("watermark"))));
    }

    @PostMapping("/backfill")
    public ApiResponse<ReviewSyncState> backfill(@RequestParam(required = false) String datasetKey,
                                                 @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                                 @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "索引回填");
        return ApiResponse.ok(syncService.startBackfill(datasetKey));
    }

    @PostMapping("/backfill/step")
    public ApiResponse<ReviewSyncState> step(@RequestParam(defaultValue = "500") int size,
                                             @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                             @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "推进回填");
        return ApiResponse.ok(syncService.backfillStep(size));
    }

    /** 按业务日期窗口重建索引（补数/切换物理索引后重新装载）。 */
    @PostMapping("/rebuild")
    public ApiResponse<Map<String, Object>> rebuild(@RequestParam String start,
                                                    @RequestParam(required = false) String end,
                                                    @RequestParam(required = false) String datasetKey,
                                                    @RequestParam(defaultValue = "500") int batchSize,
                                                    @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                                    @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "重建索引");
        java.time.LocalDate from = java.time.LocalDate.parse(start);
        java.time.LocalDate to = end == null ? from.plusDays(1) : java.time.LocalDate.parse(end);
        return ApiResponse.ok(syncService.rebuild(from, to, datasetKey, batchSize));
    }

    /** 索引完成凭据：按「数据集 + 业务日」核对源数据、待同步事件与索引可见条数。 */
    @GetMapping("/coverage")
    public ApiResponse<java.util.List<Map<String, Object>>> coverage(@RequestParam String datasetKey,
                                                                    @RequestParam String start,
                                                                    @RequestParam(required = false) String end) {
        java.time.LocalDate from = java.time.LocalDate.parse(start);
        java.time.LocalDate to = end == null ? from.plusDays(1) : java.time.LocalDate.parse(end);
        return ApiResponse.ok(syncService.refreshCoverage(datasetKey, from, to).stream()
                .map(ReviewSyncController::coverageView).toList());
    }

    @GetMapping("/coverage/stored")
    public ApiResponse<Map<String, Object>> storedCoverage(@RequestParam String datasetKey,
                                                           @RequestParam String date) {
        return ApiResponse.ok(syncService.storedCoverage(datasetKey, java.time.LocalDate.parse(date))
                .map(ReviewSyncController::coverageView)
                .orElseGet(java.util.LinkedHashMap::new));
    }

    @PostMapping("/replay")
    public ApiResponse<Map<String, Object>> replay(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "重放失败事件");
        return ApiResponse.ok(Map.of("requeued", syncService.replayFailed()));
    }

    @PostMapping("/flush")
    public ApiResponse<Map<String, Object>> flush(@RequestParam(defaultValue = "500") int max,
                                                  @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                                  @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "手动同步 Outbox");
        return ApiResponse.ok(syncService.flushOnce(max));
    }

    private static Map<String, Object> coverageView(ReviewSyncService.DayCoverage day) {
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("bizDate", day.bizDate() == null ? null : day.bizDate().toString());
        view.put("status", day.status());
        view.put("expected", day.expected());
        view.put("indexed", day.indexed());
        view.put("pending", day.pending());
        view.put("failed", day.failed());
        view.put("watermark", day.watermark());
        view.put("indexVersion", day.indexVersion());
        view.put("sourceVersion", day.sourceVersion());
        view.put("message", day.message());
        view.put("ready", day.ready());
        view.put("zeroConfirmed", day.zeroConfirmed());
        return view;
    }
}
