package com.xiaomi.eagle.test.query;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryRequest;
import com.xiaomi.eagle.query.QueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeCatalog;
import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeSearchPort;
import static com.xiaomi.eagle.test.query.QueryTestSupport.emptyResponse;
import static com.xiaomi.eagle.test.query.QueryTestSupport.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 指标内核测试：四种状态 + 派生比率独立 + 一次性聚合。
 *
 * <p>这里验的不是「算得对」，而是「不该给数的时候没给数」：
 * 分母为零、索引缺失、查询失败都必须显式表达，不能被压成 0。
 */
class MetricKernelTest {

    private static final String PREFIX = "eagle-mvp-reviews-official-v2-sandbox";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private QueryProperties properties;
    private FakeSearchPort port;
    private QueryService queryService;
    private MetricService metricService;

    @BeforeEach
    void setUp() {
        properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        port = new FakeSearchPort().withIndex(PREFIX + "-202611");
        queryService = new QueryService(new ProductService(new FakeCatalog(), properties), port,
                properties, new MetricsProperties());
        metricService = new MetricService(queryService, new MetricsProperties());
    }

    @Test
    @DisplayName("范围内确实为 0 → ZERO（口径完整），不是 UNKNOWN")
    void legalZeroIsZero() {
        port.respondWith(response(0, 0, 0, 0, 0, 0));
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        MetricModels.MetricValue t = result.value(MetricContract.MetricId.T);
        assertEquals(MetricStatus.ZERO, t.status());
        assertEquals(0L, t.count());
        assertEquals(0.0, t.value(), 1e-9);
        assertTrue(t.reason().contains("确实为 0"));
        assertEquals(QueryDataStatus.OK, result.dataStatus());
    }

    @Test
    @DisplayName("分母为零 → N/A 且 value=null，绝不返回 0%")
    void zeroDenominatorIsNotApplicable() {
        port.respondWith(response(10, 0, 0, 0, 0, 0));
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        MetricModels.MetricValue ratio = result.value(MetricContract.MetricId.RATIO_N_C);
        assertEquals(MetricStatus.N_A, ratio.status());
        assertNull(ratio.value(), "分母为 0 时不能有数值，否则看板会画成 0%");
        assertEquals(0L, ratio.numerator());
        assertEquals(0L, ratio.denominator());
        assertTrue(ratio.reason().contains("不可除"));
        assertFalse(ratio.status().usable());
    }

    @Test
    @DisplayName("N/C 与 N/T 是两个独立 metricId，同一份计数得出不同值")
    void derivedRatiosAreIndependent() {
        port.respondWith(response(100, 50, 20, 12, 40, 8, List.of("2026-11-19"), List.of(60L)));
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        MetricModels.MetricValue nt = result.value(MetricContract.MetricId.RATIO_N_T);
        MetricModels.MetricValue nc = result.value(MetricContract.MetricId.RATIO_N_C);
        assertEquals(20.0, nt.value(), 0.0001);
        assertEquals(40.0, nc.value(), 0.0001);
        assertNotEquals(nt.metricId(), nc.metricId());
        assertEquals(100L, nt.denominator());
        assertEquals(50L, nc.denominator());
        assertEquals("N/T", nt.metricId().id());
        assertEquals("N/C", nc.metricId().id());
    }

    @Test
    @DisplayName("索引缺失 → 指标 UNKNOWN（数据缺失），不是 0")
    void missingIndexIsUnknown() {
        port.withoutIndex(PREFIX + "-202611");
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        assertEquals(QueryDataStatus.DATA_MISSING, result.dataStatus());
        MetricModels.MetricValue t = result.value(MetricContract.MetricId.T);
        assertEquals(MetricStatus.UNKNOWN, t.status());
        assertNull(t.value());
        assertNull(t.count());
        assertTrue(t.reason().contains("数据缺失"));
    }

    @Test
    @DisplayName("查询失败 → FAILED（不可当 0），比率也不可算")
    void failureIsFailed() {
        port.failing();
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        assertEquals(QueryDataStatus.FAILED, result.dataStatus());
        assertEquals(MetricStatus.FAILED, result.value(MetricContract.MetricId.T).status());
        assertEquals(MetricStatus.FAILED, result.value(MetricContract.MetricId.RATIO_N_T).status());
        assertNull(result.value(MetricContract.MetricId.RATIO_N_T).value());
        assertFalse(result.value(MetricContract.MetricId.T).status().usable());
    }

    @Test
    @DisplayName("未指定 tagIds 时 Q 是 UNKNOWN，不按 0 计入")
    void qWithoutTagsIsUnknown() {
        port.respondWith(response(100, 50, 20, 12, 40, 0));
        MetricModels.MetricComputation result = metricService.compute(context(),
                new MetricService.MetricRequest(List.of("T", "Q", "Q/N"), List.of(), "day", false, false));

        MetricModels.MetricValue q = result.value(MetricContract.MetricId.Q);
        assertEquals(MetricStatus.UNKNOWN, q.status());
        assertTrue(q.reason().contains("未指定 tagIds"));
        assertEquals(MetricStatus.UNKNOWN, result.value(MetricContract.MetricId.RATIO_Q_N).status());
    }

    @Test
    @DisplayName("指定 tagIds 后 Q 命中数参与 Q/N、Q/K 计算")
    void qWithTagsComputesRatio() {
        port.respondWith(response(100, 50, 20, 10, 40, 6, List.of("2026-11-19"), List.of(60L)));
        MetricModels.MetricComputation result = metricService.compute(context(),
                new MetricService.MetricRequest(List.of("Q", "Q/N", "Q/K"), List.of(11L), "day", false, false));

        assertEquals(6L, result.value(MetricContract.MetricId.Q).count());
        assertEquals(30.0, result.value(MetricContract.MetricId.RATIO_Q_N).value(), 0.0001);
        assertEquals(60.0, result.value(MetricContract.MetricId.RATIO_Q_K).value(), 0.0001);
        MetricModels.MetricValue qk = result.value(MetricContract.MetricId.RATIO_Q_K);
        assertEquals(6L, qk.numerator());
        assertEquals(10L, qk.denominator());
    }

    @Test
    @DisplayName("分片失败 → 结果标 DEGRADED 并带原因（数字只能当「至少这么多」）")
    void shardFailureMarksDegraded() {
        ObjectNode body = response(100, 50, 20, 10, 40, 6);
        ((ObjectNode) body.get("_shards")).put("failed", 1);
        port.respondWith(body);

        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());
        assertEquals(QueryDataStatus.DEGRADED, result.dataStatus());
        assertTrue(result.reasons().stream().anyMatch(r -> r.contains("分片失败")));
        assertNotNull(result.value(MetricContract.MetricId.T).count());
    }

    @Test
    @DisplayName("缺失日期点返回 null，不造 0；标签口径覆盖率单独给")
    void missingDaysAreNull() {
        port.respondWith(response(100, 50, 20, 12, 40, 8, List.of("2026-11-19"), List.of(60L)));
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        List<MetricModels.DayPoint> points = result.points();
        assertEquals(7, points.size(), "默认 7 天每天都要有点位");
        MetricModels.DayPoint first = points.get(0);
        assertEquals(LocalDate.of(2026, 11, 18), first.date());
        assertNull(first.total(), "没有数据的那天必须是 null，不是 0");
        MetricModels.DayPoint second = points.get(1);
        assertEquals(60L, second.total());
        assertEquals(12L, second.negative());
        assertEquals(0.5, result.snapshot().sentimentCoverage(), 0.0001);
        assertEquals(0.4, result.snapshot().tagCoverage(), 0.0001);
    }

    @Test
    @DisplayName("一次聚合同时拿到标签 Top 与 sku 分布（同屏数字同源）")
    void oneAggregationFeedsAllBuckets() {
        port.respondWith(response(100, 50, 20, 12, 40, 8, List.of("2026-11-19"), List.of(60L)));
        MetricModels.MetricComputation result = metricService.compute(context(), coreRequest());

        assertEquals(1, port.searchCalls(), "T/C/N/K/趋势/标签/平台必须一次查完");
        assertEquals(1, result.tags().size());
        assertEquals("太干", result.tags().get(0).name());
        assertEquals(3L, result.tags().get(0).negative());
        assertEquals("7001", result.skus().get(0).sku());
        assertEquals("douyin", result.platforms().get(0).platform());
    }

    // ------------------------------------------------------------------ 情感分布

    @Test
    @DisplayName("情感四项来自同一次 sentiment 分桶：正向 1/中性 1/负向 1/未确认 2")
    void sentimentDistributionComesFromSameAggregation() {
        port.respondWith(withSentimentBuckets(response(5, 3, 1, 0, 0, 0), 1, 1, 1));
        MetricModels.MetricComputation result = metricService.compute(context(), sentimentRequest());

        assertEquals(1L, result.value(MetricContract.MetricId.POSITIVE).count(), "正向");
        assertEquals(1L, result.value(MetricContract.MetricId.NEUTRAL).count(), "中性（不是 T-C 的 2）");
        assertEquals(1L, result.value(MetricContract.MetricId.NEGATIVE).count(), "负向");
        assertEquals(2L, result.value(MetricContract.MetricId.UNCONFIRMED).count(), "未确认 = T - C");
        assertEquals(3L, result.value(MetricContract.MetricId.C).count(), "C 含已确认中性");
        assertEquals(3L, result.snapshot().confirmed() - result.snapshot().negative()
                + result.value(MetricContract.MetricId.NEUTRAL).count(), "1+1+1 必须加回到 C");
        assertEquals(33.33, result.value(MetricContract.MetricId.RATIO_P_C).value(), 0.0001);
        assertEquals(1, port.searchCalls(), "情感分布不能另开一次查询");
        assertEquals("sentiment", port.lastBody().path("aggs").path("sentiment").path("terms").path("field").asText(),
                "必须从同一次聚合的 sentiment 分桶读");
    }

    @Test
    @DisplayName("C 把已确认中性算进来：filter 含 sentiment=0")
    void confirmedCountIncludesConfirmedNeutral() {
        port.respondWith(response(3, 3, 0, 0, 0, 0));
        metricService.compute(context(), sentimentRequest());

        String confirmedDsl = port.lastBody().path("aggs").path("confirmed").toString();
        assertTrue(confirmedDsl.contains("\"sentiment\":0"), () -> "中性属于已确认：" + confirmedDsl);
    }

    @Test
    @DisplayName("聚合缺失 → 情感四项 UNKNOWN（不是 0），C 仍然可用")
    void missingSentimentAggregationIsUnknown() {
        port.respondWith(response(5, 3, 1, 0, 0, 0));
        MetricModels.MetricComputation result = metricService.compute(context(), sentimentRequest());

        MetricModels.MetricValue positive = result.value(MetricContract.MetricId.POSITIVE);
        assertEquals(MetricStatus.UNKNOWN, positive.status());
        assertNull(positive.count());
        assertTrue(positive.reason().contains("聚合缺失"), () -> positive.reason());
        assertEquals(3L, result.value(MetricContract.MetricId.C).count());
        assertEquals(MetricStatus.UNKNOWN, result.value(MetricContract.MetricId.RATIO_P_C).status(),
                "分子未知时正面率也不可算");
    }

    @Test
    @DisplayName("空范围（0 条）→ 情感四项 ZERO，不是 UNKNOWN")
    void emptyRangeSentimentIsZero() {
        ObjectNode empty = withSentimentBuckets(response(0, 0, 0, 0, 0, 0), 0, 0, 0);
        port.respondWith(empty);
        MetricModels.MetricComputation result = metricService.compute(context(), sentimentRequest());

        for (MetricContract.MetricId id : MetricContract.sentimentDistribution()) {
            assertEquals(MetricStatus.ZERO, result.value(id).status(), id.id());
            assertEquals(0L, result.value(id).count(), id.id());
        }
        assertEquals(MetricStatus.N_A, result.value(MetricContract.MetricId.RATIO_P_C).status(),
                "C=0 时正面率是 N/A，不是 0%");
    }

    @Test
    @DisplayName("分片失败 → 情感四项 UNKNOWN（数字只能说「至少这么多」）")
    void shardFailureMakesSentimentUnknown() {
        ObjectNode body = withSentimentBuckets(response(5, 3, 1, 0, 0, 0), 1, 1, 1);
        ((ObjectNode) body.get("_shards")).put("failed", 1);
        port.respondWith(body);

        MetricModels.MetricComputation result = metricService.compute(context(), sentimentRequest());
        assertEquals(QueryDataStatus.DEGRADED, result.dataStatus());
        assertEquals(MetricStatus.UNKNOWN, result.value(MetricContract.MetricId.POSITIVE).status());
        assertEquals(MetricStatus.UNKNOWN, result.value(MetricContract.MetricId.UNCONFIRMED).status());
        assertNotNull(result.value(MetricContract.MetricId.T).count(), "T 仍按「至少这么多」给出");
    }

    @Test
    @DisplayName("全未确认（T=4, C=0）→ 三项 0、未确认 4、正面率 N/A")
    void allUnconfirmedRangeKeepsPositiveRatioNotApplicable() {
        port.respondWith(withSentimentBuckets(response(4, 0, 0, 0, 0, 0), 0, 0, 0));
        MetricModels.MetricComputation result = metricService.compute(context(), sentimentRequest());

        assertEquals(MetricStatus.ZERO, result.value(MetricContract.MetricId.POSITIVE).status());
        assertEquals(MetricStatus.ZERO, result.value(MetricContract.MetricId.NEUTRAL).status());
        assertEquals(MetricStatus.ZERO, result.value(MetricContract.MetricId.NEGATIVE).status());
        assertEquals(4L, result.value(MetricContract.MetricId.UNCONFIRMED).count());
        MetricModels.MetricValue ratio = result.value(MetricContract.MetricId.RATIO_P_C);
        assertEquals(MetricStatus.N_A, ratio.status());
        assertNull(ratio.value(), "分母为 0 不能返回 0%");
    }

    // ------------------------------------------------------------------ 情感指数 PSI

    @Test
    @DisplayName("PSI =（P−N）÷（P+N）×100：正向 3 / 负向 1 / 中性 2 / 未确认 4 → 50%")
    void psiUsesConfirmedPositiveAndNegative() {
        port.respondWith(withSentimentBuckets(response(10, 6, 1, 0, 0, 0), 3, 2, 1));
        MetricModels.MetricComputation result = metricService.compute(context(), psiRequest());

        MetricModels.MetricValue psi = result.value(MetricContract.MetricId.PSI);
        assertEquals(MetricStatus.OK, psi.status());
        assertEquals(50.0, psi.value(), 0.0001, "（3-1）/（3+1）=50%");
        assertEquals(3L, psi.numerator(), "分子是 sentiment=1 的条数，不是 C-N");
        assertEquals(1L, psi.denominator(), "分母里的 N 也是 sentiment=-1，不是 C");
        assertNull(psi.reason());
        assertEquals(1, port.searchCalls(), "PSI 不能另开一次查询");
        assertEquals("sentiment",
                port.lastBody().path("aggs").path("sentiment").path("terms").path("field").asText(),
                "P/N 必须从同一次聚合的 sentiment 分桶读");
    }

    @Test
    @DisplayName("正向 1 / 负向 1 → 真实 0.00（状态 OK，绝不能当成 N/A）")
    void psiZeroWhenPositiveEqualsNegative() {
        port.respondWith(withSentimentBuckets(response(2, 2, 1, 0, 0, 0), 1, 0, 1));
        MetricModels.MetricValue psi = metricService.compute(context(), psiRequest())
                .value(MetricContract.MetricId.PSI);

        assertEquals(MetricStatus.OK, psi.status(), "正负完全对峙是真实结论，不是「没有数据」");
        assertNotNull(psi.value(), "0.00 是有值的");
        assertEquals(0.0, psi.value(), 1e-9);
    }

    @Test
    @DisplayName("P+N=0（全中性 / 全未确认 / 无评论）→ ZERO + null（前端显示 N/A）")
    void psiNotApplicableWhenNoPositiveOrNegative() {
        // 全中性：6 条全部 sentiment=0
        port.respondWith(withSentimentBuckets(response(6, 6, 0, 0, 0, 0), 0, 6, 0));
        assertPsiNotApplicable(metricService.compute(context(), psiRequest()), "全中性");

        // 全未确认：T=4, C=0
        port.respondWith(withSentimentBuckets(response(4, 0, 0, 0, 0, 0), 0, 0, 0));
        assertPsiNotApplicable(metricService.compute(context(), psiRequest()), "全未确认");

        // 无评论
        port.respondWith(withSentimentBuckets(response(0, 0, 0, 0, 0, 0), 0, 0, 0));
        assertPsiNotApplicable(metricService.compute(context(), psiRequest()), "无评论");
    }

    @Test
    @DisplayName("sentiment 聚合缺失 → PSI UNKNOWN（不给 0%）")
    void psiUnknownWhenSentimentAggregationMissing() {
        port.respondWith(response(10, 6, 1, 0, 0, 0));
        MetricModels.MetricValue psi = metricService.compute(context(), psiRequest())
                .value(MetricContract.MetricId.PSI);

        assertEquals(MetricStatus.UNKNOWN, psi.status());
        assertNull(psi.value());
        assertTrue(psi.reason().contains("聚合缺失"), psi.reason());
    }

    @Test
    @DisplayName("缺正向桶（加不回 C）→ PSI UNKNOWN，不拿残缺分桶算数")
    void psiUnknownWhenPositiveBucketMissing() {
        ObjectNode body = response(10, 6, 1, 0, 0, 0);
        var buckets = ((ObjectNode) body.get("aggregations")).putObject("sentiment").putArray("buckets");
        addSentimentBucket(buckets, 0, 2);
        addSentimentBucket(buckets, -1, 1);
        port.respondWith(body);

        MetricModels.MetricValue psi = metricService.compute(context(), psiRequest())
                .value(MetricContract.MetricId.PSI);
        assertEquals(MetricStatus.UNKNOWN, psi.status());
        assertNull(psi.value(), "1+2 ≠ C=6，这批桶与 C 不是同一份数据");
        assertTrue(psi.reason().contains("INCONSISTENT"), psi.reason());
    }

    @Test
    @DisplayName("分片失败 → PSI UNKNOWN + 原因（可得分桶只能说「至少这么多」）")
    void psiUnknownOnShardFailure() {
        ObjectNode body = withSentimentBuckets(response(10, 6, 1, 0, 0, 0), 3, 2, 1);
        ((ObjectNode) body.get("_shards")).put("failed", 1);
        port.respondWith(body);

        MetricModels.MetricComputation result = metricService.compute(context(), psiRequest());
        MetricModels.MetricValue psi = result.value(MetricContract.MetricId.PSI);
        assertEquals(QueryDataStatus.DEGRADED, result.dataStatus());
        assertEquals(MetricStatus.UNKNOWN, psi.status());
        assertNull(psi.value());
        assertTrue(psi.reason().contains("数据不完整"), psi.reason());
    }

    @Test
    @DisplayName("PSI 不动情感不变量：P+M+N 仍等于 C，中性不进分子分母")
    void psiKeepsSentimentInvariant() {
        // 正向 4 / 中性 2 / 负向 2 → C=8, T=12
        port.respondWith(withSentimentBuckets(response(12, 8, 2, 0, 0, 0), 4, 2, 2));
        MetricModels.MetricComputation result = metricService.compute(context(), psiRequest());

        long positive = result.value(MetricContract.MetricId.POSITIVE).count();
        long neutral = result.value(MetricContract.MetricId.NEUTRAL).count();
        long negative = result.value(MetricContract.MetricId.NEGATIVE).count();
        assertEquals(result.snapshot().confirmed(), positive + neutral + negative, "P+M+N 必须加回到 C");
        assertEquals(33.33, result.value(MetricContract.MetricId.PSI).value(), 0.0001, "（4-2）/（4+2）");
        assertEquals(50.0, result.value(MetricContract.MetricId.RATIO_P_C).value(), 0.0001, "P/C 分母含中性");
        assertNotEquals(result.value(MetricContract.MetricId.RATIO_P_C).value(),
                result.value(MetricContract.MetricId.PSI).value(),
                "P/C 与 PSI 分母不同，不能互相当替代");
    }

    // ------------------------------------------------------------------ 夹具

    private void assertPsiNotApplicable(MetricModels.MetricComputation result, String scene) {
        MetricModels.MetricValue psi = result.value(MetricContract.MetricId.PSI);
        assertEquals(MetricStatus.ZERO, psi.status(), scene + "：P+N=0 是确定事实，用 ZERO");
        assertNull(psi.value(), scene + "：分母为零不能写 0%");
        assertEquals(0L, psi.numerator(), scene);
        assertEquals(0L, psi.denominator(), scene);
        assertTrue(psi.reason().contains("P+N=0"), scene + "：" + psi.reason());
    }

    /** PSI 一族 + 情感四项：看板首排与问答装配走的就是这一组。 */
    private MetricService.MetricRequest psiRequest() {
        return new MetricService.MetricRequest(
                List.of("T", "C", "N", "POSITIVE", "NEUTRAL", "NEGATIVE", "UNCONFIRMED", "P/C", "PSI"),
                List.of(), "day", false, false);
    }

    private QueryContext context() {
        return queryService.open(new QueryRequest(null, "7001", null, null, null, List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of(), List.of(), null, null, null, null, null, null), TODAY);
    }

    private MetricService.MetricRequest coreRequest() {
        return new MetricService.MetricRequest(List.of("T", "C", "N", "K", "N/T", "N/C"), List.of(),
                "day", true, true);
    }

    /** 情感四项 + 正面率：问答装配走的就是这一组。 */
    private MetricService.MetricRequest sentimentRequest() {
        return new MetricService.MetricRequest(
                List.of("T", "C", "N", "POSITIVE", "NEUTRAL", "NEGATIVE", "UNCONFIRMED", "P/C"),
                List.of(), "day", true, true);
    }

    /** 给响应补一份 sentiment 分桶：key=1 正向、0 中性、-1 负向。 */
    private ObjectNode withSentimentBuckets(ObjectNode response, long positive, long neutral, long negative) {
        var buckets = ((ObjectNode) response.get("aggregations")).putObject("sentiment").putArray("buckets");
        addSentimentBucket(buckets, 1, positive);
        addSentimentBucket(buckets, 0, neutral);
        addSentimentBucket(buckets, -1, negative);
        return response;
    }

    private void addSentimentBucket(com.fasterxml.jackson.databind.node.ArrayNode buckets, int key, long count) {
        ObjectNode bucket = buckets.addObject();
        bucket.put("key", key);
        bucket.put("doc_count", count);
    }

    private ObjectNode response(long total, long confirmed, long negative, long kNeg, long tagged, long tagHit) {
        return response(total, confirmed, negative, kNeg, tagged, tagHit, List.of(), List.of());
    }

    private ObjectNode response(long total, long confirmed, long negative, long kNeg, long tagged, long tagHit,
                                List<String> days, List<Long> skuTotals) {
        ObjectNode response = emptyResponse();
        ((ObjectNode) response.get("hits")).putObject("total").put("value", total);
        ObjectNode aggs = (ObjectNode) response.get("aggregations");
        aggs.putObject("confirmed").put("doc_count", confirmed);
        aggs.putObject("negative").put("doc_count", negative);
        aggs.putObject("kNeg").put("doc_count", kNeg);
        aggs.putObject("tagged").put("doc_count", tagged);
        aggs.putObject("tagHit").put("doc_count", tagHit);
        aggs.putObject("watermark").put("value", 1764000000000L);

        var byDay = aggs.putObject("byDay").putArray("buckets");
        for (String day : days) {
            ObjectNode bucket = byDay.addObject();
            bucket.put("key_as_string", day);
            bucket.put("doc_count", 60);
            bucket.putObject("confirmed").put("doc_count", 30);
            bucket.putObject("negative").put("doc_count", 12);
        }

        var platforms = aggs.putObject("platforms").putArray("buckets");
        ObjectNode platform = platforms.addObject();
        platform.put("key", "douyin");
        platform.put("doc_count", 80);
        platform.putObject("negative").put("doc_count", 16);

        ObjectNode tagBucket = aggs.putObject("tags").putObject("leaf").putObject("byId")
                .putArray("buckets").addObject();
        tagBucket.put("key", 11);
        tagBucket.put("doc_count", 5);
        tagBucket.putObject("neg").put("doc_count", 3);
        ObjectNode tagSource = tagBucket.putObject("meta").putObject("hits").putArray("hits")
                .addObject().putObject("_source");
        tagSource.putObject("tags").put("tagId", 11).put("name", "太干")
                .put("path", "肤感>太干").put("level", 4);

        var skuBuckets = aggs.putObject("bySku").putArray("buckets");
        ObjectNode sku = skuBuckets.addObject();
        sku.put("key", "7001");
        sku.put("doc_count", skuTotals.isEmpty() ? 100 : skuTotals.get(0));
        sku.putObject("negative").put("doc_count", negative);
        return response;
    }
}
