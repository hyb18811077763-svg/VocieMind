package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.CrawlTask;
import com.xiaomi.eagle.service.BeautyDemoGuard;
import com.xiaomi.eagle.service.CrawlService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 采风工程 —— 采集任务提交与执行。 */
@Tag(name = "05-采集任务", description = "采风任务提交、代理执行与回传落库")
@RestController
@RequestMapping("/api/collect")
@RequiredArgsConstructor
public class CrawlController {

    private final CrawlService crawlService;
    private final BeautyDemoGuard beautyDemoGuard;

    @Operation(summary = "采集任务列表")
    @GetMapping("/tasks")
    public ApiResponse<Page<ViewModels.CrawlTaskView>> tasks(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(crawlService.page(page, size));
    }

    @Operation(summary = "提交采集任务")
    @PostMapping("/tasks")
    public ApiResponse<CrawlTask> submit(
            @RequestParam(required = false) String platform,
            @RequestParam(required = false, defaultValue = "COMMENT") String taskType,
            @RequestParam(required = false) Long productId,
            @RequestParam(required = false) String productTitle,
            @RequestParam(required = false) String targetUrl) {
        beautyDemoGuard.denyUpstream("提交采集任务");
        return ApiResponse.ok(crawlService.submit(platform, taskType, productId, productTitle, targetUrl));
    }

    @Operation(summary = "执行采集任务（抓取 → 识别 → 入库 → 索引）")
    @PostMapping("/tasks/{id}/execute")
    public ApiResponse<CrawlTask> execute(@PathVariable Long id) {
        beautyDemoGuard.denyUpstream("执行采集任务");
        return ApiResponse.ok(crawlService.execute(id));
    }
}
