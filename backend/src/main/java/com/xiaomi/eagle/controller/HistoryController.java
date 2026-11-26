package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.service.HistoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 历史对比 —— 同一款产品或同一家品牌在日 / 月 / 年三个粒度上的口碑差异。
 *
 * <p>用于看出历史差异：某段时间 PSI / 好评率 / 差评率是否在劣化。
 */
@Tag(name = "06-历史对比", description = "同一产品或品牌在日 / 月 / 年粒度上的 PSI 与好评率历史对比")
@RestController
@RequestMapping("/api/history")
@RequiredArgsConstructor
public class HistoryController {

    private final HistoryService historyService;

    @Operation(summary = "历史对比（sku 或 brandId 二选一，可叠加品类 / 渠道）")
    @GetMapping("/compare")
    public ApiResponse<HistoryService.Compare> compare(
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) Long brandId,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) Long channelId) {
        return ApiResponse.ok(historyService.compare(sku, brandId, categoryId, channelId));
    }
}
