package com.xiaomi.eagle.platform.cleaned;

import com.xiaomi.eagle.dto.ViewModels;

import java.time.LocalDate;
import java.util.List;

/**
 * 清洗库只读统计端口：只覆盖看板的概览 / 趋势 / 排行三类数字。
 *
 * <p>评论正文、情感、标签、搜索与 AI 引文仍走 MVP 演示库（H2 + classpath jsonl），
 * 因为正式契约库的 {@code content} 表只有元数据，没有正文和按条情感。
 * 后续若要整体切库，只替换本接口实现，不动 {@code /api/dashboard} 的对外形状。
 */
public interface CleanedStatsPort {

    /** 概览：起止日按 stat_date 过滤，channel 固定 ALL。 */
    ViewModels.Overview overview(LocalDate start, LocalDate end, String skuName, String categoryName);

    /** 趋势：period 支持 day / week / month，周键与现有 H2 一致（yyyy-Www）。 */
    List<ViewModels.TrendPoint> trend(LocalDate start, LocalDate end,
                                      String skuName, String categoryName,
                                      String period, Integer periods);

    /** 商品排行：name 返回中文商品名（product.name），code 返回中文名以对齐现有前端。 */
    List<ViewModels.RankItem> skuRanking(LocalDate start, LocalDate end, String categoryName, int limit);

    /** 品类排行。 */
    List<ViewModels.RankItem> categoryRanking(LocalDate start, LocalDate end, String skuName, int limit);

    /** 供状态接口展示，例如 mysql / h2。 */
    default String source() {
        return "mysql";
    }
}
