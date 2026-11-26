package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.ai.AiFactsService;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.report.ReportL6MetricSource;
import com.xiaomi.eagle.report.ReportMetricService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNarrativeService;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.service.StatisticsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 指标来源开关：默认吃 L6；旧 MySQL 口径只在显式配置时使用，并且必须标记降级。
 *
 * <p>「保留旧实现」不等于「两套并存随便用」：同一句差评率出现两个数，比没有报告更糟。
 * 所以 legacy 一旦上场，报告只能是基础版，并把原因写进 validation。
 */
class ReportMetricSourceSwitchTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 25);

    private ReportProperties properties;
    private FakeL6Source l6;
    private FakeFacts facts;
    private ReportMetricService service;

    @BeforeEach
    void setUp() {
        properties = new ReportProperties();
        l6 = new FakeL6Source();
        facts = new FakeFacts(new FakeStatistics());
        service = new ReportMetricService(facts, new FakeStatistics(), null, properties, l6,
                new ReportNarrativeService());
    }

    @Test
    @DisplayName("默认走 L6：不标记降级，headline 由权威指标生成")
    void defaultsToL6() {
        Map<String, Object> out = service.collect(scope(), null, null);

        assertEquals("l6", out.get("metricSource"));
        assertEquals(Boolean.FALSE, out.get("degraded"));
        assertNotNull(out.get("headline"));
        assertTrue(String.valueOf(out.get("headline")).contains("10 条"));
        assertEquals(0, l6.failures, "L6 正常时不应触发回落");
    }

    @Test
    @DisplayName("显式配置 legacy：出数成功，但报告标记降级并写原因")
    void legacyIsMarkedDegraded() {
        properties.setMetricSource("legacy");

        Map<String, Object> out = service.collect(scope(), null, null);

        assertEquals("legacy", out.get("metricSource"));
        assertEquals(Boolean.TRUE, out.get("degraded"));
        assertEquals("LEGACY_METRIC_SOURCE", out.get("degradedReason"));
        assertEquals(4L, metrics(out).get("totalComments"));
        assertEquals(4L, metrics(out).get("T"));
        assertEquals("OK", status(out).get("T"));
        assertTrue(String.valueOf(out.get("headline")).contains("4 条"));
    }

    @Test
    @DisplayName("L6 不可用且未开启回落：直接失败，不偷偷换口径")
    void l6FailureDoesNotSilentlyFallBack() {
        l6.failWith = new IllegalStateException("ES 连接失败");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.collect(scope(), null, null));
        assertTrue(e.getMessage().contains("ES 连接失败"));
    }

    @Test
    @DisplayName("显式开启回落：legacy 兜底可用，但带 LEGACY_FALLBACK 降级标记")
    void explicitFallbackIsMarked() {
        properties.setLegacyFallbackEnabled(true);
        l6.failWith = new IllegalStateException("ES 连接失败");

        Map<String, Object> out = service.collect(scope(), null, null);

        assertEquals("legacy", out.get("metricSource"));
        assertEquals(Boolean.TRUE, out.get("degraded"));
        assertTrue(String.valueOf(out.get("degradedReason")).startsWith("LEGACY_FALLBACK"));
        assertEquals(4L, metrics(out).get("totalComments"));
    }

    // ------------------------------------------------------------------ 夹具

    private static ReportModels.ReportScope scope() {
        return ReportModels.ReportScope.of(ReportModels.DAILY, BIZ_DATE, "美妆", true, "7002");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metrics(Map<String, Object> out) {
        return (Map<String, Object>) out.get("metrics");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(Map<String, Object> out) {
        return (Map<String, Object>) out.get("metricStatus");
    }

    /** 假 L6 取数：不连 ES，直接给一份「T=10 / C=8 / N=3」的结果。 */
    private static final class FakeL6Source extends ReportL6MetricSource {

        private RuntimeException failWith;
        private int failures;

        private FakeL6Source() {
            super(null, null, null, null, null, new ReportProperties());
        }

        @Override
        public Map<String, Object> collect(ReportModels.ReportScope scope, ReportMetricService.Window window) {
            if (failWith != null) {
                failures++;
                throw failWith;
            }
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("totalComments", 10L);
            metrics.put("goodCount", 5L);
            metrics.put("midCount", 2L);
            metrics.put("badCount", 3L);
            metrics.put("badRate", 30.0d);
            metrics.put("T", 10L);
            metrics.put("C", 8L);
            metrics.put("N", 3L);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("reportType", scope.reportType());
            out.put("bizDate", scope.bizDate().toString());
            out.put("scopeKey", scope.scopeKey());
            out.put("scope", Map.of("datasetKey", scope.datasetKey(),
                    "sku", scope.sku() == null ? "" : scope.sku(), "wholeDataset", scope.sku() == null));
            out.put("range", Map.of("start", scope.bizDate().toString(), "end", scope.bizDate().toString(),
                    "days", 1, "previousStart", scope.bizDate().minusDays(1).toString(),
                    "previousEnd", scope.bizDate().minusDays(1).toString(),
                    "trendStart", scope.bizDate().minusDays(6).toString(),
                    "trendEnd", scope.bizDate().toString()));
            out.put("metrics", metrics);
            out.put("metricStatus", Map.of("T", "OK", "C", "OK", "N", "OK", "N/T", "OK",
                    "totalComments", "OK", "badCount", "OK", "badRate", "OK"));
            out.put("metricNotes", Map.of());
            out.put("metricSource", "l6");
            out.put("degraded", false);
            out.put("metricsAvailable", true);
            Map<String, Object> comparison = new LinkedHashMap<>();
            comparison.put("available", false);
            comparison.put("previous", null);
            out.put("comparison", comparison);
            out.put("trend", List.of());
            out.put("tags", List.of());
            out.put("skus", List.of());
            out.put("evidence", List.of());
            out.put("zeroComments", false);
            return out;
        }
    }

    /** MySQL 统计替身：只回一份固定 Overview，不碰数据库。 */
    private static final class FakeStatistics extends StatisticsService {

        private FakeStatistics() {
            super(null, null, null, null, null, null, null, null, null);
        }

        @Override
        public ViewModels.Overview overview(MetricQuery query) {
            ViewModels.Overview overview = new ViewModels.Overview();
            overview.setTotalComments(4L);
            overview.setGoodCount(2L);
            overview.setMidCount(1L);
            overview.setBadCount(1L);
            overview.setPsi(33.33d);
            overview.setGoodRate(50.0d);
            overview.setBadRate(25.0d);
            return overview;
        }

        @Override
        public List<ViewModels.TrendPoint> trend(MetricQuery query) {
            return List.of();
        }
    }

    /** 事实服务替身：只保留纯函数，把落库查询全部短路。 */
    private static final class FakeFacts extends AiFactsService {

        private FakeFacts(StatisticsService statisticsService) {
            super(statisticsService, null, null, null, null);
        }

        @Override
        public List<AiDemoModels.AlertBrief> alertsCovering(LocalDate start, LocalDate end) {
            return List.of();
        }

        @Override
        public List<AiDemoModels.SkuStat> skuStats(LocalDate start, LocalDate end) {
            return List.of();
        }

        @Override
        public List<ViewModels.FocusPoint> negativeTags(MetricQuery query, int limit) {
            return List.of();
        }

        @Override
        public List<AiDemoModels.Quote> quotes(MetricQuery base) {
            return List.of();
        }
    }
}
