package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.service.WarningCenterService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 预警中心 —— 先看异常，再定优先级。
 *
 * <p>概览指标、差评问题聚类、预警处置队列三块，全部基于真实评论与预警记录计算。
 */
@Tag(name = "08-预警中心", description = "异常概览、差评问题聚类与预警处置队列")
@RestController
@RequestMapping("/api/warning")
@RequiredArgsConstructor
public class WarningCenterController {

    private final WarningCenterService warningCenterService;

    @Operation(summary = "概览：待处理预警 / 高危 / 近7天差评占比 / 评论量异常机型")
    @GetMapping("/summary")
    public ApiResponse<WarningCenterService.Summary> summary(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days) {
        return ApiResponse.ok(warningCenterService.summary(query, days));
    }

    @Operation(summary = "差评问题聚类（按差评条数排序，附代表性观点）")
    @GetMapping("/cluster")
    public ApiResponse<WarningCenterService.Cluster> cluster(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days) {
        return ApiResponse.ok(warningCenterService.cluster(query, days));
    }

    @Operation(summary = "预警处置队列（按优先级与触发时间排序）")
    @GetMapping("/queue")
    public ApiResponse<List<WarningCenterService.QueueItem>> queue(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(required = false) String status) {
        return ApiResponse.ok(warningCenterService.queue(query, days, status));
    }
}
