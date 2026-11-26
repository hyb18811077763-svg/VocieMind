package com.xiaomi.eagle.test.query;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.query.EvidenceService;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryReadService;
import com.xiaomi.eagle.query.QueryRequest;
import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.QueryViews;
import com.xiaomi.eagle.query.TopicSupportService;
import com.xiaomi.eagle.service.AlertService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeCatalog;
import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeSearchPort;
import static com.xiaomi.eagle.test.query.QueryTestSupport.emptyResponse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 门面与八项专题的装配测试：值、状态、分母、版本必须一起出现在返回体里。
 *
 * <p>这里不验业务正确性（前面三个测试类负责），验的是「专题不许各自开查」——
 * 核心指标 + 趋势 + 平台 + 标签 + sku 必须来自同一次聚合，否则同屏会出现两个 T。
 */
class QueryReadServiceTest {

    private static final String PREFIX = "eagle-mvp-reviews-official-v2-sandbox";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private QueryProperties properties;
    private FakeSearchPort port;
    private QueryReadService readService;
    private TopicSupportService topicService;

    @BeforeEach
    void setUp() {
        properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        properties.setSeries(java.util.Map.of("星耀系列", List.of("7001", "7003")));
        port = new FakeSearchPort().withIndex(PREFIX + "-202611");
        port.respondWith(aggregations());

        MetricsProperties metricsProperties = new MetricsProperties();
        ProductService productService = new ProductService(new FakeCatalog(), properties);
        QueryService queryService = new QueryService(productService, port, properties, metricsProperties);
        MetricService metricService = new MetricService(queryService, metricsProperties);
        MetricPolicy policy = new MetricPolicy(metricsProperties);
        readService = new QueryReadService(queryService, productService, metricService, policy,
                new EvidenceService(queryService));

        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        ObjectProvider<OfficialReadinessService> readiness = factory.getBeanProvider(OfficialReadinessService.class);
        ObjectProvider<AlertService> alerts = factory.getBeanProvider(AlertService.class);
        topicService = new TopicSupportService(queryService, productService, metricService, policy,
                readiness, alerts);
    }

    @Test
    @DisplayName("指标接口返回值+状态+分母+覆盖率+版本，并带环比三态")
    void metricsResponseCarriesEverything() {
        QueryViews.MetricsResponse response = readService.metrics(request(true), TODAY);

        assertEquals("OK", response.dataStatus());
        assertEquals(6, response.metrics().size());
        assertEquals("l6-metric-contract-v3", response.versions().metricContract(),
                "v3 新增情感指数 PSI（P−N)/(P+N)，口径变更必须升版本，历史结论不能静默改义");
        assertEquals("metric-policy-v1", response.versions().policy());
        assertEquals(0.7, response.coverage().sentimentCoverage(), 0.0001);
        assertEquals(100L, response.sample().total());
        assertNotNull(response.sample().resultVersion());
        assertEquals(7, response.points().size());
        assertNull(response.points().get(0).total(), "缺失日期点必须是 null");

        QueryViews.MetricView n = response.metrics().stream()
                .filter(m -> "N".equals(m.metricId())).findFirst().orElseThrow();
        assertEquals(20.0, n.value(), 0.0001);
        assertEquals("OK", n.status());

        assertEquals(6, response.comparison().size());
        QueryViews.ComparisonView ratio = response.comparison().stream()
                .filter(c -> "N/T".equals(c.metricId())).findFirst().orElseThrow();
        assertEquals(20.0, ratio.current(), 0.0001);
        assertEquals(20.0, ratio.previous(), 0.0001, "上一周期由 scope 派生，区间等长");
        assertEquals("FALSE", ratio.verdict(), "没有变化就不是上升，但不是「证明不了」");
        assertEquals(2, port.searchCalls(), "当前 + 上一周期各一次");
    }

    @Test
    @DisplayName("八项专题一次装配：核心/趋势/情感/质量/平台/同级/风险/就绪")
    void topicsAssembleAllEightSections() {
        QueryViews.TopicBundle bundle = topicService.topics(request(false), TODAY);

        assertEquals("OK", bundle.dataStatus());
        assertEquals(100L, bundle.core().total());
        assertEquals(20L, bundle.core().negative());
        assertEquals(20.0, bundle.core().negativeRate(), 0.0001);
        assertEquals(70.0, bundle.core().confirmedShare(), 0.0001);

        assertEquals("day", bundle.trend().granularity());
        assertEquals(7, bundle.trend().points().size());
        assertNotNull(bundle.trend().watermark());

        assertEquals(40L, bundle.sentiment().confirmedPositive().longValue(),
                "正面只数 sentiment=1：C-N 的 50 把 10 条已确认中性算进去了");
        assertEquals(10L, bundle.sentiment().neutral().longValue(), "已确认中性单列，不再偷偷并进正面");
        assertEquals(20L, bundle.sentiment().confirmedNegative().longValue());
        assertEquals(30L, bundle.sentiment().unconfirmed().longValue());
        assertEquals(30.0, bundle.sentiment().unconfirmedRatio(), 0.0001);
        assertEquals("OK", bundle.sentiment().status());
        assertEquals(70L, bundle.sentiment().confirmedPositive() + bundle.sentiment().neutral()
                + bundle.sentiment().confirmedNegative(), "三项必须加回到 C=70");
        assertTrue(bundle.sentiment().note().contains("标签口径"));

        assertEquals(0.4, bundle.quality().tagCoverage(), 0.0001);
        assertEquals(1, bundle.quality().topIssues().size());
        assertEquals(11L, bundle.quality().topIssues().get(0).tagId());
        assertEquals(60.0, bundle.quality().topIssues().get(0).negativeRatio(), 0.0001);
        assertEquals(7, bundle.quality().topIssues().get(0).trend().size(), "Top1 问题带单问题趋势");

        assertEquals(1, bundle.platforms().size());
        assertEquals(100.0, bundle.platforms().get(0).contribution(), 0.0001);

        assertEquals(2, bundle.peers().size(), "同级商品来自已确认系列分组");
        assertNull(bundle.peers().get(0).total(), "同级没查数据时给 null，不造 0");

        assertEquals("UNKNOWN", bundle.readiness().state(), "就绪未知不能当作已就绪");
        assertNotNull(bundle.readiness().comparisonVerdict());
        assertEquals(1L, bundle.readiness().continuousDays());
        assertTrue(bundle.risk().source().contains("AlertService"));
        assertFalse(bundle.readiness().reasons().isEmpty());
    }

    @Test
    @DisplayName("同级对比在系列范围内直接读 sku 桶，不再逐商品开查")
    void peersReadSkuBucketsWhenSeriesQueried() {
        QueryRequest series = new QueryRequest(null, null, null, "星耀系列", null, List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of(), List.of(), null, null, null, null, null, null);

        QueryViews.TopicBundle bundle = topicService.topics(series, TODAY);

        assertEquals(List.of("7001", "7003"), bundle.scope().skus());
        assertEquals(2, bundle.peers().size());
        assertEquals("7001", bundle.peers().get(0).sku());
        assertEquals(100L, bundle.peers().get(0).total());
        assertEquals("7003", bundle.peers().get(1).sku());
        assertNull(bundle.peers().get(1).total(), "该 sku 本次无数据 → null，不是 0");
    }

    @Test
    @DisplayName("首排核心带 PSI：(P−N)/(P+N)×100，与情感分布同一份聚合")
    void coreCarriesPsiFromSameAggregation() {
        QueryViews.TopicBundle bundle = topicService.topics(request(false), TODAY);
        QueryViews.CoreView core = bundle.core();

        // 原四项字段口径不变（旧调用方不受影响）
        assertEquals(100L, core.total());
        assertEquals(20L, core.negative());
        assertEquals(70L, core.confirmed());
        assertEquals(20.0, core.negativeRate(), 0.0001);
        assertEquals(70.0, core.confirmedShare(), 0.0001);

        // 新增：PSI（正向 40 / 负向 20 → 33.33）
        assertEquals(33.33, core.psi(), 0.0001);
        assertEquals("OK", core.psiStatus());
        assertNull(core.psiReason());
        assertTrue(core.psiFormula().contains("P"), core.psiFormula());
        assertEquals(40L, core.psiPositive().longValue());
        assertEquals(20L, core.psiNegative().longValue());
        assertEquals(bundle.sentiment().confirmedPositive(), core.psiPositive(), "P 与情感分布同源");
        assertEquals(bundle.sentiment().confirmedNegative(), core.psiNegative(), "N 与情感分布同源");
        assertNotNull(core.resultVersion());
    }

    @Test
    @DisplayName("切 SKU / 日期 / 平台 / 数据集：PSI 与四项始终来自同一个 QueryContext")
    void psiAndCoreShareOneContextAcrossFilters() {
        LocalDate from = LocalDate.of(2026, 11, 18);
        LocalDate to = LocalDate.of(2026, 11, 25);
        List<QueryRequest> requests = List.of(
                requestFor("ds:美妆:official", "7001", List.of(), from, to),
                requestFor("ds:美妆:official", "7003", List.of(), from, to),
                requestFor("ds:美妆:official", "7001", List.of(), from.minusDays(7), from),
                requestFor("ds:美妆:official", "7001", List.of("douyin"), from, to),
                requestFor("ds:美妆:demo", "7001", List.of(), from, to));

        List<String> versions = new ArrayList<>();
        for (QueryRequest candidate : requests) {
            QueryViews.TopicBundle bundle = topicService.topics(candidate, TODAY);
            QueryViews.CoreView core = bundle.core();
            String scope = candidate.datasetKey() + "/" + candidate.sku() + "/" + candidate.platforms();

            assertEquals(bundle.sentiment().confirmedPositive(), core.psiPositive(), scope + "：P 不同源");
            assertEquals(bundle.sentiment().confirmedNegative(), core.psiNegative(), scope + "：N 不同源");
            assertEquals(psiOf(core.psiPositive(), core.psiNegative()), core.psi(), 0.0001,
                    scope + "：PSI 必须由同一份 P/N 算出");
            assertEquals(MetricService.ratio(core.negative(), core.total()), core.negativeRate(), 0.0001,
                    scope + "：N/T 也来自同一份计数");
            assertNotNull(core.resultVersion(), scope);
            assertEquals("l6-metric-contract-v3", bundle.versions().metricContract(),
                    scope + "：首排四项 + PSI 必须打同一个契约版本");
            versions.add(core.resultVersion());
        }

        assertEquals(requests.size(), versions.stream().distinct().count(),
                "不同范围必须给出不同 resultVersion，否则说明版本号没覆盖 scope：" + versions);

        // 同一请求重复查询：同一份数据 → 同一版本号
        assertEquals(versions.get(0), topicService.topics(requests.get(0), TODAY).core().resultVersion());
    }

    /** 与后端同一个公式（两位小数）：用来证明 PSI 不是前端/别处另算的数。 */
    private Double psiOf(Long positive, Long negative) {
        if (positive == null || negative == null || positive + negative == 0L) {
            return null;
        }
        return Math.round((positive - negative) * 100.0 / (positive + negative) * 100d) / 100d;
    }

    // ------------------------------------------------------------------ 夹具

    private QueryRequest requestFor(String datasetKey, String sku, List<String> platforms,
                                    LocalDate from, LocalDate to) {
        return new QueryRequest(datasetKey, sku, null, null, null, platforms, from, to, null, null, "day",
                List.of("T", "C", "N", "N/T", "PSI"), List.of(), null, false, null, null, "req-psi", null);
    }

    private QueryRequest request(boolean compare) {
        return new QueryRequest("ds:美妆:official", "7001", null, null, null, List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of("T", "C", "N", "K", "N/T", "N/C"), List.of(), null, compare, null, null, "req-test", null);
    }

    private ObjectNode aggregations() {
        ObjectNode response = emptyResponse();
        ((ObjectNode) response.get("hits")).putObject("total").put("value", 100);
        ObjectNode aggs = (ObjectNode) response.get("aggregations");
        aggs.putObject("confirmed").put("doc_count", 70);
        aggs.putObject("negative").put("doc_count", 20);
        // 同一份 sentiment 分桶：正向 40 / 中性 10 / 负向 20（40+10+20 == C=70），未确认 100-70
        var sentimentBuckets = aggs.putObject("sentiment").putArray("buckets");
        sentimentBuckets.addObject().put("key", 1).put("doc_count", 40);
        sentimentBuckets.addObject().put("key", 0).put("doc_count", 10);
        sentimentBuckets.addObject().put("key", -1).put("doc_count", 20);
        aggs.putObject("kNeg").put("doc_count", 12);
        aggs.putObject("tagged").put("doc_count", 40);
        aggs.putObject("tagHit").put("doc_count", 8);
        aggs.putObject("watermark").put("value", 1764000000000L);

        ObjectNode bucket = aggs.putObject("byDay").putArray("buckets").addObject();
        bucket.put("key_as_string", "2026-11-24");
        bucket.put("doc_count", 20);
        bucket.putObject("confirmed").put("doc_count", 10);
        bucket.putObject("negative").put("doc_count", 4);

        ObjectNode platform = aggs.putObject("platforms").putArray("buckets").addObject();
        platform.put("key", "douyin");
        platform.put("doc_count", 100);
        platform.putObject("negative").put("doc_count", 20);

        ObjectNode tag = aggs.putObject("tags").putObject("leaf").putObject("byId")
                .putArray("buckets").addObject();
        tag.put("key", 11);
        tag.put("doc_count", 5);
        tag.putObject("neg").put("doc_count", 3);
        ObjectNode source = tag.putObject("meta").putObject("hits").putArray("hits")
                .addObject().putObject("_source");
        source.putObject("tags").put("tagId", 11).put("name", "太干").put("path", "肤感>太干").put("level", 4);

        ObjectNode sku = aggs.putObject("bySku").putArray("buckets").addObject();
        sku.put("key", "7001");
        sku.put("doc_count", 100);
        sku.putObject("negative").put("doc_count", 20);
        return response;
    }
}
