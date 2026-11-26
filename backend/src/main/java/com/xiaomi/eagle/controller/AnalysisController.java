package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.CommentService;
import com.xiaomi.eagle.service.StatisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** 监控分析 —— 模块占比、聚焦点、标签树、渠道对比、评论明细与下载。 */
@Tag(name = "02-监控分析", description = "模块占比、聚焦点、标签分布、渠道对比、评论明细与导出")
@RestController
@RequestMapping("/api/analysis")
@RequiredArgsConstructor
public class AnalysisController {

    private static final DateTimeFormatter FILE_DT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final StatisticsService statisticsService;
    private final CommentService commentService;

    @Operation(summary = "一级模块评论占比（好 / 中 / 差配色）")
    @GetMapping("/module-ratio")
    public ApiResponse<List<ViewModels.ModuleRatio>> moduleRatio(@ModelAttribute MetricQuery query) {
        return ApiResponse.ok(statisticsService.moduleRatio(query));
    }

    @Operation(summary = "聚焦点（讨论最集中的标签点）")
    @GetMapping("/focus-points")
    public ApiResponse<List<ViewModels.FocusPoint>> focusPoints(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "12") int limit) {
        return ApiResponse.ok(statisticsService.focusPoints(query, limit));
    }

    @Operation(summary = "标签分布树（旭日图数据）")
    @GetMapping("/tag-tree")
    public ApiResponse<List<ViewModels.TagNode>> tagTree(@ModelAttribute MetricQuery query) {
        return ApiResponse.ok(statisticsService.tagTree(query));
    }

    @Operation(summary = "渠道对比")
    @GetMapping("/channel-compare")
    public ApiResponse<List<ViewModels.ChannelCompare>> channelCompare(@ModelAttribute MetricQuery query) {
        return ApiResponse.ok(statisticsService.channelCompare(query));
    }

    @Operation(summary = "评论明细下钻")
    @GetMapping("/comments")
    public ApiResponse<PageResult<ViewModels.CommentView>> comments(
            @ModelAttribute MetricQuery query,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(commentService.page(query, keyword, page, size));
    }

    @Operation(summary = "评论表格下载（CSV / Excel 可直接打开）")
    @GetMapping("/export/comments")
    public ResponseEntity<Resource> exportComments(
            @ModelAttribute MetricQuery query,
            @RequestParam(required = false) String keyword) {
        byte[] csv = commentService.exportCsv(query, keyword);
        String name = "美妆舆情评论明细_" + LocalDate.now().format(FILE_DT) + ".csv";
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded)
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .contentLength(csv.length)
                .body(new ByteArrayResource(csv));
    }
}
