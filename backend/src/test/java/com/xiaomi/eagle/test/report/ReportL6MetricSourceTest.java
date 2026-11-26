package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.report.ReportL6MetricSource;
import com.xiaomi.eagle.report.ReportMetricService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNarrativeService;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.test.query.QueryTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 报告取数改用 L6 口径后的三道验收：窗口映射、数字一致、特殊态不落成 0。
 *
 * <p>用假的 {@link MetricService} 顶掉 ES：这里要验的是「报告层怎么换算窗口、怎么读状态」，
 * 不是聚合 DSL（那部分在 MetricKernelTest 里）。真 ES 一旦进单测，失败原因就说不清了。
 */
class ReportL6MetricSourceTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 25);
    /** 周三：自然周 = 11-23 ~ 11-29，上一周 = 11-16 ~ 11-22。 */
    private static final String SANDBOX_INDEX = "eagle-mvp-reviews-official-v2-sandbox-202611";

    private ReportProperties properties;
    private QueryProperties queryProperties;
    private FakeMetricService metricService;
    private ReportL6MetricSource source;
    private ReportMetricService windows;

    @BeforeEach
    void setUp() {
        properties = new ReportProperties();
        queryProperties = new QueryProperties();
        queryProperties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        queryProperties.setSandbox(true);
        MetricsProperties metricsProperties = new MetricsProperties();
        QueryService queryService = new QueryService(
                new ProductService(new QueryTestSupport.FakeCatalog(), queryProperties),
                new QueryTestSupport.FakeSearchPort().withIndex(SANDBOX_INDEX),
                queryProperties, metricsProperties);
        metricService = new FakeMetricService(queryService);
        source = new ReportL6MetricSource(metricService, queryService, queryProperties, metricsProperties,
                null, properties);
        // 只借它的 window()：窗口是报告侧唯一该有的时间计算，必须直接被验证
        windows = new ReportMetricService(null, null, null, properties, source, new ReportNarrativeService());
    }

    @Test
    @DisplayName("日报窗口 → [bizDate 00:00, bizDate+1 00:00)，对比期与近 7 天趋势各自独立")
    void dailyWindowMapsToHalfOpenRanges() {
        metricService.respond(ctx -> healthy(ctx, 10, 8, 3));
        ReportModels.ReportScope scope = scope(ReportModels.DAILY);
        ReportMetricService.Window window = windows.window(ReportModels.DAILY, scope, null);
        source.collect(scope, window);

        assertEquals(3, metricService.contexts.size(), "本期 + 对比期 + 趋势各一次聚合");
        assertRange(metricService.contexts.get(0), "2026-11-25T00:00", "2026-11-26T00:00");
        assertRange(metricService.contexts.get(1), "2026-11-24T00:00", "2026-11-25T00:00");
        assertRange(metricService.contexts.get(2), "2026-11-19T00:00", "2026-11-26T00:00");

        QueryScope current = metricService.contexts.get(0).scope();
        assertEquals(scope.datasetKey(), current.datasetKey(), "数据集必须原样传给 L6");
        assertEquals(List.of("7002"), current.skus(), "单商品报告要带 sku 过滤，不能返回全盘数");
        assertEquals(MetricContract.VERSION, metricService.contexts.get(0).metricContractVersion());
    }

    @Test
    @DisplayName("周报窗口 → 完整自然周，趋势不重复查一次")
    void weeklyWindowMapsToWeekRanges() {
        metricService.respond(ctx -> healthy(ctx, 10, 8, 3));
        ReportModels.ReportScope scope = scope(ReportModels.WEEKLY);
        ReportMetricService.Window window = windows.window(ReportModels.WEEKLY, scope, null);

        assertEquals(LocalDate.of(2026, 11, 23), window.start());
        assertEquals(LocalDate.of(2026, 11, 29), window.end());
        assertEquals(LocalDate.of(2026, 11, 16), window.previousStart());
        assertEquals(LocalDate.of(2026, 11, 22), window.previousEnd());

        source.collect(scope, window);
        assertEquals(2, metricService.contexts.size(), "趋势窗口等于本期窗口时复用本期结果");
        assertRange(metricService.contexts.get(0), "2026-11-23T00:00", "2026-11-30T00:00");
        assertRange(metricService.contexts.get(1), "2026-11-16T00:00", "2026-11-23T00:00");
    }

    @Test
    @DisplayName("payload.metrics 与 L6 值逐项一致：T/C/N 与比率都由契约算")
    void payloadMetricsMatchL6Values() {
        metricService.respond(ctx -> healthy(ctx, 10, 8, 3));
        Map<String, Object> out = source.collect(scope(ReportModels.DAILY), dailyWindow());

        Map<String, Object> metrics = map(out.get("metrics"));
        assertEquals(10L, metrics.get("totalComments"));
        assertEquals(5L, metrics.get("goodCount"), "好评 = C - N");
        assertEquals(2L, metrics.get("midCount"), "中评 = T - C");
        assertEquals(3L, metrics.get("badCount"));
        assertEquals(30.0d, (Double) metrics.get("badRate"), 0.001d);
        assertEquals(10L, metrics.get("T"));
        assertEquals(8L, metrics.get("C"));
        assertEquals(3L, metrics.get("N"));
        assertEquals(30.0d, (Double) metrics.get("badRateNT"), 0.001d);
        assertEquals(37.5d, (Double) metrics.get("badRateNC"), 0.001d);
        assertEquals(0.8d, (Double) metrics.get("sentimentCoverage"), 0.0001d);

        Map<String, Object> status = map(out.get("metricStatus"));
        assertEquals("OK", status.get("T"));
        assertEquals("OK", status.get("N/T"));
        assertEquals("OK", status.get("totalComments"));
        assertEquals(Boolean.TRUE, out.get("metricsAvailable"));
        assertEquals("l6", out.get("metricSource"));
        assertEquals("result-v-test", out.get("metricResultVersion"));
    }

    @Test
    @DisplayName("本期确为 0 → ZERO：计数写 0，比率写 N/A，不是 UNKNOWN")
    void zeroIsZeroNotUnknown() {
        metricService.respond(ctx -> healthy(ctx, 0, 0, 0));
        Map<String, Object> out = source.collect(scope(ReportModels.DAILY), dailyWindow());

        Map<String, Object> metrics = map(out.get("metrics"));
        assertEquals(0L, metrics.get("totalComments"));
        assertEquals(0L, metrics.get("badCount"));
        assertNull(metrics.get("badRate"), "分母 0 时比率不可用，不能写 0%");
        assertEquals("ZERO", map(out.get("metricStatus")).get("T"));
        assertEquals("N/A", map(out.get("metricStatus")).get("N/T"));
        assertEquals(Boolean.TRUE, out.get("metricsAvailable"), "确为 0 的报告照常出解读");
        assertEquals(Boolean.TRUE, out.get("zeroComments"));
    }

    @Test
    @DisplayName("索引缺失 → UNKNOWN：数字留空、状态可辨、报告判定为不可用")
    void missingIndexIsUnknown() {
        metricService.respond(ctx -> broken(ctx, MetricStatus.UNKNOWN, "索引缺失：eagle-mvp-reviews-official-v2-sandbox-202610"));
        Map<String, Object> out = source.collect(scope(ReportModels.DAILY), dailyWindow());

        assertNull(map(out.get("metrics")).get("totalComments"), "UNKNOWN 不能写成 0");
        assertNull(map(out.get("metrics")).get("badRate"));
        Map<String, Object> status = map(out.get("metricStatus"));
        assertEquals("UNKNOWN", status.get("T"));
        assertEquals("UNKNOWN", status.get("N"));
        assertEquals(Boolean.FALSE, out.get("metricsAvailable"));
        assertTrue(String.valueOf(out.get("metricsUnavailableReason")).contains("T=UNKNOWN"));
        assertTrue(String.valueOf(map(out.get("metricNotes")).get("T")).contains("索引缺失"));
    }

    @Test
    @DisplayName("查询失败 → FAILED：与 UNKNOWN 分开表达，都不落成 0")
    void failedIsFailed() {
        metricService.respond(ctx -> broken(ctx, MetricStatus.FAILED, "ES 连接失败"));
        Map<String, Object> out = source.collect(scope(ReportModels.DAILY), dailyWindow());

        assertNull(map(out.get("metrics")).get("totalComments"));
        assertEquals("FAILED", map(out.get("metricStatus")).get("T"));
        assertEquals("FAILED", map(out.get("metricStatus")).get("N"));
        assertEquals(Boolean.FALSE, out.get("metricsAvailable"));
        assertTrue(String.valueOf(out.get("metricsUnavailableReason")).contains("FAILED"));
    }

    @Test
    @DisplayName("对比期与趋势：数字同源，缺失日期不补 0")
    void comparisonAndTrendKeepNulls() {
        metricService.respond(ctx -> {
            LocalDate from = ctx.scope().range().fromInclusive().toLocalDate();
            if (from.equals(BIZ_DATE)) {
                return healthy(ctx, 10, 8, 3);
            }
            if (from.equals(BIZ_DATE.minusDays(1))) {
                return healthy(ctx, 5, 4, 1);
            }
            return trend(ctx);
        });
        Map<String, Object> out = source.collect(scope(ReportModels.DAILY), dailyWindow());

        Map<String, Object> comparison = map(out.get("comparison"));
        assertEquals(Boolean.TRUE, comparison.get("available"));
        assertEquals(5L, map(comparison.get("previous")).get("totalComments"));
        assertEquals(10.0d, (Double) comparison.get("badRateDelta"), 0.001d);
        assertEquals(5L, comparison.get("totalDelta"));

        List<Map<String, Object>> trend = rows(out.get("trend"));
        assertEquals(2, trend.size());
        assertEquals("2026-11-19", trend.get(0).get("period"));
        assertEquals(50.0d, (Double) trend.get(0).get("badRate"), 0.001d);
        assertNull(trend.get(1).get("total"), "没有数据的日期不能补 0");
        assertNull(trend.get(1).get("badRate"));

        List<Map<String, Object>> tags = rows(out.get("tags"));
        assertEquals(1, tags.size());
        assertEquals(3L, tags.get(0).get("negativeCount"));
        assertEquals(3L, tags.get(0).get("negativeTotal"));
        assertEquals(100.0d, (Double) tags.get(0).get("sharePct"), 0.001d);
    }

    // ------------------------------------------------------------------ 夹具

    private ReportModels.ReportScope scope(String reportType) {
        return ReportModels.ReportScope.of(reportType, BIZ_DATE, "美妆", true, "7002");
    }

    private ReportMetricService.Window dailyWindow() {
        return windows.window(ReportModels.DAILY, scope(ReportModels.DAILY), null);
    }

    private static void assertRange(QueryContext context, String from, String to) {
        QueryTimeRange range = context.scope().range();
        assertEquals(LocalDateTime.parse(from), range.fromInclusive());
        assertEquals(LocalDateTime.parse(to), range.toExclusive());
    }

    private static MetricModels.MetricComputation healthy(QueryContext context, long total, long confirmed,
                                                          long negative) {
        return build(context,
                count(MetricContract.MetricId.T, total),
                count(MetricContract.MetricId.C, confirmed),
                count(MetricContract.MetricId.N, negative),
                count(MetricContract.MetricId.K, negative),
                ratio(MetricContract.MetricId.RATIO_N_T, negative, total),
                ratio(MetricContract.MetricId.RATIO_N_C, negative, confirmed),
                List.of(new MetricModels.DayPoint(context.scope().range().fromInclusive().toLocalDate(),
                                total, confirmed, negative),
                        new MetricModels.DayPoint(context.scope().range().toExclusive().toLocalDate(),
                                null, null, null)),
                List.of(new MetricModels.TagBucket(11L, "包装破损", "质量/包装", total, negative)),
                List.of(new MetricModels.SkuBucket("7002", total, negative)),
                QueryDataStatus.OK, null);
    }

    /** 趋势窗口：第一天 2 条 1 负面（50%），第二天完全没数据。 */
    private static MetricModels.MetricComputation trend(QueryContext context) {
        LocalDate from = context.scope().range().fromInclusive().toLocalDate();
        return build(context,
                count(MetricContract.MetricId.T, 2),
                count(MetricContract.MetricId.C, 2),
                count(MetricContract.MetricId.N, 1),
                count(MetricContract.MetricId.K, 1),
                ratio(MetricContract.MetricId.RATIO_N_T, 1, 2),
                ratio(MetricContract.MetricId.RATIO_N_C, 1, 2),
                List.of(new MetricModels.DayPoint(from, 2L, 2L, 1L),
                        new MetricModels.DayPoint(from.plusDays(1), null, null, null)),
                List.of(), List.of(), QueryDataStatus.OK, null);
    }

    private static MetricModels.MetricComputation broken(QueryContext context, MetricStatus status, String reason) {
        return build(context,
                new MetricModels.MetricValue(MetricContract.MetricId.T, null, null, status, null, null, reason),
                new MetricModels.MetricValue(MetricContract.MetricId.C, null, null, status, null, null, reason),
                new MetricModels.MetricValue(MetricContract.MetricId.N, null, null, status, null, null, reason),
                new MetricModels.MetricValue(MetricContract.MetricId.K, null, null, status, null, null, reason),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_T, null, null, status, null, null, reason),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_C, null, null, status, null, null, reason),
                List.of(), List.of(), List.of(), QueryDataStatus.DATA_MISSING, reason);
    }

    private static MetricModels.MetricValue count(MetricContract.MetricId id, long value) {
        return new MetricModels.MetricValue(id, (double) value, value,
                value == 0L ? MetricStatus.ZERO : MetricStatus.OK, value, null,
                value == 0L ? "范围内确实为 0" : null);
    }

    private static MetricModels.MetricValue ratio(MetricContract.MetricId id, long numerator, long denominator) {
        Double value = MetricService.ratio(numerator, denominator);
        return new MetricModels.MetricValue(id, value, null,
                value == null ? MetricStatus.N_A : MetricStatus.OK, numerator, denominator,
                value == null ? "分母为零" : null);
    }

    private static MetricModels.MetricComputation build(QueryContext context,
                                                        MetricModels.MetricValue t,
                                                        MetricModels.MetricValue c,
                                                        MetricModels.MetricValue n,
                                                        MetricModels.MetricValue k,
                                                        MetricModels.MetricValue nt,
                                                        MetricModels.MetricValue nc,
                                                        List<MetricModels.DayPoint> points,
                                                        List<MetricModels.TagBucket> tags,
                                                        List<MetricModels.SkuBucket> skus,
                                                        QueryDataStatus dataStatus, String reason) {
        List<MetricContract.MetricId> ids = List.of(MetricContract.MetricId.T, MetricContract.MetricId.C,
                MetricContract.MetricId.N, MetricContract.MetricId.K, MetricContract.MetricId.RATIO_N_T,
                MetricContract.MetricId.RATIO_N_C);
        MetricModels.MetricSnapshot snapshot = new MetricModels.MetricSnapshot(
                t.count() == null ? 0L : t.count(), c.count() == null ? 0L : c.count(),
                n.count() == null ? 0L : n.count(), k.count() == null ? 0L : k.count(),
                tags.isEmpty() ? 0L : tags.get(0).negative(), t.count() == null ? 0L : t.count(),
                1_760_000_000_000L, dataStatus, reason == null ? List.of() : List.of(reason), "result-v-test");
        return new MetricModels.MetricComputation(context, snapshot, ids, List.of(t, c, n, k, nt, nc),
                points, List.of(), tags, skus, dataStatus, reason == null ? List.of() : List.of(reason));
    }

    /** 假 MetricService：只记录上下文并返回预置结果，绝不碰 ES。 */
    private static final class FakeMetricService extends MetricService {

        private final List<QueryContext> contexts = new ArrayList<>();
        private Function<QueryContext, MetricModels.MetricComputation> responder = ctx -> healthy(ctx, 10, 8, 3);

        private FakeMetricService(QueryService queryService) {
            super(queryService, new MetricsProperties());
        }

        private FakeMetricService respond(Function<QueryContext, MetricModels.MetricComputation> next) {
            this.responder = next;
            return this;
        }

        @Override
        public MetricModels.MetricComputation compute(QueryContext context, MetricRequest request) {
            contexts.add(context);
            return responder.apply(context);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item instanceof Map<?, ?> map) {
                    rows.add((Map<String, Object>) map);
                }
            }
        }
        return rows;
    }
}
