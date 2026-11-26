package com.xiaomi.eagle.test.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryProperties;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeCatalog;
import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeSearchPort;
import static com.xiaomi.eagle.test.query.QueryTestSupport.emptyResponse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 看板两期比较：上期基线、四项变化、平台与问题增量的装配。
 *
 * <p>这里守三条：
 * <ul>
 *   <li>上期必须由同一 scope 派生（紧邻等长自然日），不能另定窗口；</li>
 *   <li>「不可判定」不能被写成「没变化」，样本不足/覆盖率不足要保留原因；</li>
 *   <li>问题增量只对同一标签版本的两期分布做，缺桶给 null 而不是 0。</li>
 * </ul>
 */
class DashboardCompareTest {

    private static final String PREFIX = "eagle-mvp-reviews-official-v2-sandbox";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private FakeSearchPort port;
    private TopicSupportService topicService;

    @BeforeEach
    void setUp() {
        QueryProperties properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        properties.setSeries(java.util.Map.of("星耀系列", List.of("7001", "7003")));
        port = new FakeSearchPort().withIndex(PREFIX + "-202611");

        MetricsProperties metricsProperties = new MetricsProperties();
        ProductService productService = new ProductService(new FakeCatalog(), properties);
        QueryService queryService = new QueryService(productService, port, properties, metricsProperties);
        MetricService metricService = new MetricService(queryService, metricsProperties);
        MetricPolicy policy = new MetricPolicy(metricsProperties);

        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        ObjectProvider<OfficialReadinessService> readiness = factory.getBeanProvider(OfficialReadinessService.class);
        ObjectProvider<AlertService> alerts = factory.getBeanProvider(AlertService.class);
        topicService = new TopicSupportService(queryService, productService, metricService, policy,
                readiness, alerts);
    }

    @Test
    @DisplayName("本期转差：PSI 下降、负面上升，变化按策略判 TRUE 并带驱动问题")
    void worsePeriodProducesChangesWithDriver() {
        AtomicInteger calls = new AtomicInteger();
        // 第 1 次=本期（P50/N30/T100），第 2 次=上期（P60/N10/T100），第 3 次=单问题趋势
        port.respond(body -> calls.getAndIncrement() == 0 ? snapshot(100, 50, 30, 8) : snapshot(100, 60, 10, 5));

        QueryViews.TopicBundle bundle = topicService.topics(request(), TODAY);

        QueryViews.BaselineView baseline = bundle.baseline();
        assertEquals("2026-11-11", baseline.from(), "上期必须是紧邻的等长区间");
        assertEquals("2026-11-17", baseline.to(), "上期结束于本期开始前一天");
        assertEquals(7L, baseline.days());
        assertEquals("OK", baseline.status());
        assertEquals(10L, baseline.negative());
        assertEquals(71.43, baseline.psi(), 0.0001);

        QueryViews.DeltaView psi = delta(bundle, "PSI");
        assertEquals(25.0, psi.current(), 0.0001);
        assertEquals(71.43, psi.previous(), 0.0001);
        assertEquals(-46.43, psi.delta(), 0.0001);
        assertEquals("TRUE", psi.verdict(), "PSI 下降超过最小可判差异，方向成立");
        assertEquals("pp", psi.unit());

        QueryViews.DeltaView negative = delta(bundle, "N");
        assertEquals(30.0, negative.current(), 0.0001);
        assertEquals(10.0, negative.previous(), 0.0001);
        assertEquals(20.0, negative.delta(), 0.0001);
        assertEquals("TRUE", negative.verdict());

        List<QueryViews.ChangeView> changes = bundle.changes();
        assertFalse(changes.isEmpty(), "有成立的变化时必须出现在重点变化里");
        QueryViews.ChangeView nChange = changes.stream().filter(c -> "N".equals(c.metricId()))
                .findFirst().orElseThrow();
        assertEquals("主要来自 太干（负面 +3）", nChange.driver(), "驱动问题来自同一标签版本的两期增量");
        assertEquals(100L, nChange.sample());

        QueryViews.PlatformView platform = bundle.platforms().get(0);
        assertEquals(30.0, platform.negativeRate(), 0.0001);
        assertEquals(10.0, platform.previousNegativeRate(), 0.0001);
        assertEquals(20.0, platform.negativeRateDelta(), 0.0001);
        assertEquals("OK", platform.compareStatus());

        QueryViews.IssueView issue = bundle.quality().topIssues().get(0);
        assertEquals(8L, issue.negative());
        assertEquals(5L, issue.previousNegative());
        assertEquals(3L, issue.negativeDelta());
    }

    @Test
    @DisplayName("上期无样本：给 ZERO 基线、变化不可判定，不把 0 条当「暴涨」")
    void zeroBaselineIsNotComparable() {
        AtomicInteger calls = new AtomicInteger();
        port.respond(body -> calls.getAndIncrement() == 0 ? snapshot(100, 50, 30, 8) : snapshot(0, 0, 0, 0));

        QueryViews.TopicBundle bundle = topicService.topics(request(), TODAY);

        assertEquals("ZERO", bundle.baseline().status());
        assertNull(bundle.baseline().psi(), "上期 PSI 不可算时是 null，不是 0");
        assertTrue(bundle.changes().isEmpty(), "没有上期就不能产生「重点变化」");
        for (QueryViews.DeltaView d : bundle.deltas()) {
            assertNull(d.delta(), d.metricId() + "：上期无样本时不能给差值");
            assertEquals("UNDETERMINED", d.verdict(), d.metricId() + "：证明不了 ≠ 没变化");
        }
    }

    @Test
    @DisplayName("上期样本不足：变化保留原因，重点变化为空")
    void lowSampleBaselineIsUndetermined() {
        AtomicInteger calls = new AtomicInteger();
        port.respond(body -> calls.getAndIncrement() == 0 ? snapshot(100, 50, 30, 8) : snapshot(5, 3, 1, 1));

        QueryViews.TopicBundle bundle = topicService.topics(request(), TODAY);

        QueryViews.DeltaView ratio = delta(bundle, "N/T");
        assertEquals("UNDETERMINED", ratio.verdict());
        assertTrue(ratio.reasons().stream().anyMatch(r -> r.contains("样本量")), ratio.reasons().toString());
        assertTrue(bundle.changes().isEmpty());
        assertNotNull(bundle.platforms().get(0).compareStatus());
        assertEquals("LOW_SAMPLE", bundle.platforms().get(0).compareStatus());
    }

    // ------------------------------------------------------------------ 夹具

    private QueryViews.DeltaView delta(QueryViews.TopicBundle bundle, String metricId) {
        return bundle.deltas().stream().filter(d -> metricId.equals(d.metricId())).findFirst().orElseThrow();
    }

    private QueryRequest request() {
        return new QueryRequest("ds:美妆:official", "7001", null, null, null, List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of("T", "C", "N", "N/T", "PSI"), List.of(), null, false, null, null, "req-dash", null);
    }

    /** 一份可参数化的聚合：total/positive/negative/标签负面数。 */
    private ObjectNode snapshot(long total, long positive, long negative, long tagNegative) {
        ObjectNode response = emptyResponse();
        ((ObjectNode) response.get("hits")).putObject("total").put("value", total);
        ObjectNode aggs = (ObjectNode) response.get("aggregations");
        long confirmed = positive + negative;
        aggs.putObject("confirmed").put("doc_count", confirmed);
        aggs.putObject("negative").put("doc_count", negative);
        var buckets = aggs.putObject("sentiment").putArray("buckets");
        buckets.addObject().put("key", 1).put("doc_count", positive);
        buckets.addObject().put("key", -1).put("doc_count", negative);
        aggs.putObject("kNeg").put("doc_count", tagNegative);
        aggs.putObject("tagged").put("doc_count", total);
        aggs.putObject("tagHit").put("doc_count", tagNegative);
        aggs.putObject("watermark").put("value", 1764000000000L);

        ObjectNode day = aggs.putObject("byDay").putArray("buckets").addObject();
        day.put("key_as_string", "2026-11-24");
        day.put("doc_count", total);
        day.putObject("confirmed").put("doc_count", confirmed);
        day.putObject("negative").put("doc_count", negative);

        ObjectNode platform = aggs.putObject("platforms").putArray("buckets").addObject();
        platform.put("key", "douyin");
        platform.put("doc_count", total);
        platform.putObject("negative").put("doc_count", negative);

        ObjectNode tag = aggs.putObject("tags").putObject("leaf").putObject("byId")
                .putArray("buckets").addObject();
        tag.put("key", 11);
        tag.put("doc_count", Math.max(tagNegative, 1));
        tag.putObject("neg").put("doc_count", tagNegative);
        JsonNode source = tag.putObject("meta").putObject("hits").putArray("hits")
                .addObject().putObject("_source");
        ((ObjectNode) source).putObject("tags").put("tagId", 11).put("name", "太干")
                .put("path", "肤感>太干").put("level", 4);

        ObjectNode sku = aggs.putObject("bySku").putArray("buckets").addObject();
        sku.put("key", "7001");
        sku.put("doc_count", total);
        sku.putObject("negative").put("doc_count", negative);
        return response;
    }

    /** 备用：两期一致时全部为 FALSE（不是 UNDETERMINED）。 */
    @SuppressWarnings("unused")
    private List<String> verdicts(QueryViews.TopicBundle bundle) {
        List<String> list = new ArrayList<>();
        bundle.deltas().forEach(d -> list.add(d.metricId() + "=" + d.verdict()));
        return list;
    }
}
