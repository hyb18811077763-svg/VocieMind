package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.service.CompetitiveService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 竞品分析 —— 我方 1 款商品 vs 竞品 1 款商品的口碑对比。
 *
 * <p>统一时间范围与渠道，四块内容：口碑雷达图、维度差距明细、口碑差距变化、重点口碑差异。
 */
@Tag(name = "05-竞品分析", description = "我方与竞品的维度得分对比、差距趋势与重点问题差异")
@RestController
@RequestMapping("/api/competitive")
@RequiredArgsConstructor
public class CompetitiveController {

    private final CompetitiveService competitiveService;

    @Operation(summary = "可用对比维度（四级标签体系的二级细分）")
    @GetMapping("/dims")
    public ApiResponse<List<Map<String, Object>>> dims() {
        return ApiResponse.ok(competitiveService.dims());
    }

    @Operation(summary = "概览：双方有效评论量、共同维度数与各维度得分")
    @GetMapping("/overview")
    public ApiResponse<CompetitiveService.Overview> overview(
            @RequestParam String mine,
            @RequestParam String other,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(required = false) Long channelId) {
        return ApiResponse.ok(competitiveService.overview(mine, other, days, channelId));
    }

    @Operation(summary = "所选维度的双方得分趋势（日 / 周粒度）")
    @GetMapping("/trend")
    public ApiResponse<CompetitiveService.Trend> trend(
            @RequestParam String mine,
            @RequestParam String other,
            @RequestParam String dim,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(required = false) Long channelId,
            @RequestParam(required = false) String granularity) {
        return ApiResponse.ok(competitiveService.trend(mine, other, dim, days, channelId, granularity));
    }

    @Operation(summary = "所选维度的重点问题差异（负面提及率双横条）")
    @GetMapping("/issues")
    public ApiResponse<CompetitiveService.Issues> issues(
            @RequestParam String mine,
            @RequestParam String other,
            @RequestParam String dim,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(required = false) Long channelId) {
        return ApiResponse.ok(competitiveService.issues(mine, other, dim, days, channelId));
    }
}
