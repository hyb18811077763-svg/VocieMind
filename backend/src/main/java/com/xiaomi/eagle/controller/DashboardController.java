package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.ai.OpinionRankingService;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.StatisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 鹰眼看板 —— 品类 / 机型维度概览、趋势与排行。 */
@Tag(name = "01-鹰眼看板", description = "概览指标卡、情感指数趋势、口碑排行")
@RestController
@RequestMapping("/api/dashboard")
@RequiredArgsConstructor
public class DashboardController {

    private final StatisticsService statisticsService;
    private final OpinionRankingService opinionRankingService;

    @Operation(summary = "概览指标（PSI / 好评率 / 差评率 / 评论量 / 环比 / 行业均值）")
    @GetMapping("/overview")
    public ApiResponse<ViewModels.Overview> overview(@ModelAttribute MetricQuery query) {
        return ApiResponse.ok(statisticsService.overview(query));
    }

    @Operation(summary = "情感指数趋势（日 / 周 / 月）")
    @GetMapping("/trend")
    public ApiResponse<List<ViewModels.TrendPoint>> trend(@ModelAttribute MetricQuery query) {
        return ApiResponse.ok(statisticsService.trend(query));
    }

    @Operation(summary = "当日舆情排行（按差评率降序；首页前 3 与日报共用；只读，不打模型）")
    @GetMapping("/opinion-ranking")
    public ApiResponse<ViewModels.OpinionRanking> opinionRanking(
            @RequestParam(required = false) String date) {
        return ApiResponse.ok(opinionRankingService.ranking(date));
    }

    @Operation(summary = "口碑排行（dimension=sku|category）")
    @GetMapping("/ranking")
    public ApiResponse<List<ViewModels.RankItem>> ranking(
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "sku") String dimension,
            @RequestParam(defaultValue = "20") int limit) {
        List<ViewModels.RankItem> list = "category".equalsIgnoreCase(dimension)
                ? statisticsService.categoryRanking(query, limit)
                : statisticsService.skuRanking(query, limit);
        return ApiResponse.ok(list);
    }
}
