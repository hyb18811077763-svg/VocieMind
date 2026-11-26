package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.service.DataWorkbenchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 数据管理工作台 —— 数据质量、关键词统计与评论明细来源追溯。 */
@Tag(name = "09-数据管理", description = "数据质量概览、关键词出现统计、评论明细来源追溯")
@RestController
@RequestMapping("/api/workbench")
@RequiredArgsConstructor
public class DataWorkbenchController {

    private final DataWorkbenchService dataWorkbenchService;

    @Operation(summary = "数据质量概览（原始记录 / 去重后 / 重复率 / 本批新增）")
    @GetMapping("/quality")
    public ApiResponse<DataWorkbenchService.Quality> quality(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(required = false) String source) {
        return ApiResponse.ok(dataWorkbenchService.quality(query, days, source));
    }

    @Operation(summary = "关键词出现统计（词频 + 命中评论数）")
    @GetMapping("/keywords")
    public ApiResponse<List<DataWorkbenchService.KeywordStat>> keywords(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "8") int limit) {
        return ApiResponse.ok(dataWorkbenchService.keywordStats(query, days, limit));
    }
}
