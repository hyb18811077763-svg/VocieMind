package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.service.EmployeeDashboardService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 员工看板 —— 整体负面趋势与机型问题增长榜。
 *
 * <p>首页主图从「情感指数趋势」改为「负面评论数 + 负面占比」，把优先级留给负面变化。
 */
@Tag(name = "01-鹰眼看板·员工首页", description = "整体负面趋势、机型问题增长榜")
@RestController
@RequestMapping("/api/dashboard")
@RequiredArgsConstructor
public class EmployeeDashboardController {

    private final EmployeeDashboardService employeeDashboardService;

    @Operation(summary = "整体负面趋势（近 N 天每日负面数与负面占比，并与上一同长周期对比）")
    @GetMapping("/negative-trend")
    public ApiResponse<EmployeeDashboardService.NegTrend> negativeTrend(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days) {
        return ApiResponse.ok(employeeDashboardService.negativeTrend(query, days));
    }

    @Operation(summary = "机型问题增长榜（本期 / 上期 / 增量 / 增幅，按增量降序）")
    @GetMapping("/problem-growth")
    public ApiResponse<EmployeeDashboardService.Growth> problemGrowth(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days) {
        return ApiResponse.ok(employeeDashboardService.problemGrowth(query, days));
    }
}
