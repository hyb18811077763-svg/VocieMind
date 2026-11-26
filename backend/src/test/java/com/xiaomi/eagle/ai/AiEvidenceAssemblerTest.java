package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.StatisticsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 数据回显的数字口径：钉死精华A 在 2026-11-12 的 30 / 18 / 60 / -33.33，
 * 以及「没有前一日就不给环比、排名图第 1 名按差评率」。
 */
class AiEvidenceAssemblerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 12);

    private StatisticsService statisticsService;
    private AiEvidenceAssembler assembler;

    @BeforeEach
    void setUp() {
        statisticsService = mock(StatisticsService.class);
        BeautyDemoDatasetService datasetService = mock(BeautyDemoDatasetService.class);
        when(datasetService.commentDateRange())
                .thenReturn(new LocalDate[]{LocalDate.of(2026, 10, 15), LocalDate.of(2026, 11, 13)});
        assembler = new AiEvidenceAssembler(statisticsService, datasetService);
    }

    private ViewModels.Overview overview(long total, long bad, double badRate, double psi) {
        return ViewModels.Overview.builder()
                .totalComments(total).badCount(bad).badRate(badRate).psi(psi)
                .build();
    }

    private ViewModels.RankItem rank(String name, long total, long bad, double badRate) {
        return ViewModels.RankItem.builder()
                .name(name).total(total).badCount(bad).badRate(badRate).build();
    }

    @Test
    void cardsMatchTheAnchorNumbersAndSkipDeltaWithoutPreviousDay() {
        // 前一日（11-11）在数据集区间内但没有评论 → previousOverview 返回 null → 不出环比
        when(statisticsService.overview(any(MetricQuery.class))).thenReturn(null);
        when(statisticsService.trend(any(MetricQuery.class))).thenReturn(List.of());

        AiDemoModels.EvidenceBlock block = assembler.build("SKU_STATUS", "演示护肤精华A", DAY, DAY,
                Map.of("totalComments", 30, "badCount", 18, "badRate", 60.0, "psi", -33.33),
                List.of(), List.of("get_sku_status(date=2026-11-12)"));

        assertNotNull(block);
        assertEquals(4, block.getMetrics().size());
        Map<String, AiDemoModels.EvidenceMetric> byKey = new java.util.HashMap<>();
        block.getMetrics().forEach(item -> byKey.put(item.getKey(), item));
        assertEquals(30.0, ((Number) byKey.get("totalComments").getValue()).doubleValue(), 1e-9);
        assertEquals(18.0, ((Number) byKey.get("badCount").getValue()).doubleValue(), 1e-9);
        assertEquals(60.0, ((Number) byKey.get("badRate").getValue()).doubleValue(), 1e-9);
        assertEquals(-33.33, ((Number) byKey.get("psi").getValue()).doubleValue(), 1e-9);
        // 没有前一日：deltaText 必须为空，前端才不会画出假箭头
        assertNull(byKey.get("totalComments").getDeltaText());
        assertNull(byKey.get("badRate").getDeltaText());
    }

    @Test
    void deltaUsesPreviousDayAndDirectionsFollowReputationNotSign() {
        when(statisticsService.overview(any(MetricQuery.class))).thenReturn(overview(24, 13, 54.17, -21.33));
        when(statisticsService.trend(any(MetricQuery.class))).thenReturn(List.of());

        AiDemoModels.EvidenceBlock block = assembler.build("SKU_STATUS", "演示护肤精华A", DAY, DAY,
                Map.of("totalComments", 30, "badCount", 18, "badRate", 60.0, "psi", -33.33),
                List.of(), List.of());

        Map<String, AiDemoModels.EvidenceMetric> byKey = new java.util.HashMap<>();
        block.getMetrics().forEach(item -> byKey.put(item.getKey(), item));
        assertEquals("较上日 +6 条", byKey.get("totalComments").getDeltaText());
        // 评论量涨了不是风险信号 → 中性色
        assertEquals("neutral", byKey.get("totalComments").getDeltaDirection());
        // 差评率上升是坏事 → down（红）；PSI 下降是坏事 → down（红）
        assertEquals("down", byKey.get("badRate").getDeltaDirection());
        assertEquals("down", byKey.get("psi").getDeltaDirection());
    }

    @Test
    void rankingChartPutsWorstSkuLastWithAnchorValue() {
        when(statisticsService.overview(any(MetricQuery.class))).thenReturn(null);
        when(statisticsService.skuRanking(any(MetricQuery.class), anyInt())).thenReturn(List.of(
                rank("演示护肤精华A", 30, 18, 60.0),
                rank("演示口红A", 40, 20, 50.0),
                rank("演示粉底液A", 30, 9, 30.0)
        ));

        AiDemoModels.EvidenceBlock block = assembler.build("RANKING", "演示护肤精华A", DAY, DAY,
                Map.of(), List.of(), List.of("get_sku_ranking(date=2026-11-12, metric=badRate)"));

        assertNotNull(block);
        AiDemoModels.EvidenceChart chart = block.getCharts().get(0);
        assertEquals("bar", chart.getType());
        // 升序排列：最后一个是最差的那个，图上永远在最上面
        assertEquals("演示护肤精华A", chart.getCategories().get(2));
        assertEquals(60.0, ((Number) chart.getSeries().get(0).getData().get(2)).doubleValue(), 1e-9);
        // 摘录/来源/跳转仍要有，前端才画得全
        assertTrue(block.getLinks().size() >= 2);
    }

    @Test
    void trendChartKeepsMissingDaysNullInsteadOfZero() {
        when(statisticsService.overview(any(MetricQuery.class))).thenReturn(null);
        when(statisticsService.trend(any(MetricQuery.class))).thenReturn(List.of(
                ViewModels.TrendPoint.builder().period("2026-11-12").badRate(60.0).build()
        ));

        AiDemoModels.EvidenceBlock block = assembler.build("TREND", "演示护肤精华A", DAY, DAY,
                Map.of(), List.of(), List.of());

        AiDemoModels.EvidenceChart line = block.getCharts().stream()
                .filter(chart -> "line".equals(chart.getType()))
                .findFirst().orElseThrow();
        List<? extends Number> data = line.getSeries().get(0).getData();
        // 7 天窗口里只有末日有数，前 6 天必须是 null（不能被补成 0%）
        assertEquals(7, data.size());
        assertNull(data.get(0));
        assertEquals(60.0, ((Number) data.get(6)).doubleValue(), 1e-9);
    }
}
