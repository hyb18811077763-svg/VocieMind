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
import com.xiaomi.eagle.query.QueryResolutionException;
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
import java.util.List;

import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeCatalog;
import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeSearchPort;
import static com.xiaomi.eagle.test.query.QueryTestSupport.emptyResponse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全部商品范围：显式范围模式、授权商品全集、商品表现排行。
 *
 * <p>守四件事：
 * <ul>
 *   <li>{@code scopeMode=ALL_PRODUCTS} 是显式声明，不与 sku/series 混用，拼错的值报错而不是悄悄按单品算；</li>
 *   <li>全局范围把维表里的商品全集展开成显式 sku 条件——空集合绝不能变成「不加过滤」（那就是越权全量）；</li>
 *   <li>排行按「两期都够样本」的负面增量排序，缺基数的商品排在后面并写明原因；</li>
 *   <li>全局模式不再输出「同类商品对比」，避免两个表格抢同一块位置。</li>
 * </ul>
 */
class AllProductsScopeTest {

    private static final String PREFIX = "eagle-mvp-reviews-official-v2-sandbox";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private FakeSearchPort port;
    private QueryService queryService;
    private TopicSupportService topicService;

    @BeforeEach
    void setUp() {
        QueryProperties properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        port = new FakeSearchPort().withIndex(PREFIX + "-202611");

        MetricsProperties metricsProperties = new MetricsProperties();
        ProductService productService = new ProductService(new FakeCatalog(), properties);
        queryService = new QueryService(productService, port, properties, metricsProperties);
        MetricService metricService = new MetricService(queryService, metricsProperties);
        MetricPolicy policy = new MetricPolicy(metricsProperties);

        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        ObjectProvider<OfficialReadinessService> readiness = factory.getBeanProvider(OfficialReadinessService.class);
        ObjectProvider<AlertService> alerts = factory.getBeanProvider(AlertService.class);
        topicService = new TopicSupportService(queryService, productService, metricService, policy,
                readiness, alerts);
    }

    @Test
    @DisplayName("全部商品是显式模式：不填任何商品条件也能通过，且不生成商品定位")
    void allProductsNeedsNoProductField() {
        QueryRequest request = request(QueryRequest.ALL_PRODUCTS);
        assertTrue(request.allProducts());
        assertEquals(QueryRequest.ALL_PRODUCTS, request.scopeModeName());
        assertNull(request.productQuery(), "全部商品模式不产出单品定位");
    }

    @Test
    @DisplayName("全部商品与 sku/series 同时给：直接拒绝，不猜优先级")
    void allProductsConflictsWithProductField() {
        QueryRequest withSku = new QueryRequest("ds:美妆:official", "7001", null, null, null, List.of(),
                LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of("T"), List.of(), null, false, null, null, "req-x", QueryRequest.ALL_PRODUCTS);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, withSku::productQuery);
        assertTrue(error.getMessage().contains("互斥"), error.getMessage());
        // 真正的拦截点在解析之前：只校验 productQuery 时，全局分支根本不走它
        IllegalArgumentException early = assertThrows(IllegalArgumentException.class, withSku::validateScope);
        assertTrue(early.getMessage().contains("互斥"), early.getMessage());
    }

    @Test
    @DisplayName("不认识的 scopeMode 报错：静默按单品处理会把「全部商品」算成一个商品的数")
    void unknownScopeModeIsRejected() {
        QueryRequest request = new QueryRequest("ds:美妆:official", null, null, null, null, List.of(),
                LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of("T"), List.of(), null, false, null, null, "req-x", "ALL");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, request::productQuery);
        assertTrue(error.getMessage().contains("不支持的 scopeMode"), error.getMessage());
    }

    @Test
    @DisplayName("全局范围解析成商品全集：下架商品的历史评论也纳入，ES 条件里带齐 sku")
    void globalScopeExpandsToAllCatalogSkus() {
        port.respond(body -> emptyResponse());

        QueryService.Opened opened = queryService.openResolved(request(QueryRequest.ALL_PRODUCTS), TODAY);

        assertEquals(List.of("7001", "7003", "9601"), opened.context().scope().skus(),
                "下架商品不排除：历史评论属于范围");
        assertEquals(com.xiaomi.eagle.query.ProductResolution.Status.RESOLVED, opened.resolution().status());

        topicService.topics(request(QueryRequest.ALL_PRODUCTS), TODAY);
        assertFalse(port.searchBodies().isEmpty(), "专题查询必须真的发出去");
        for (JsonNode body : port.searchBodies()) {
            String raw = body.toString();
            assertTrue(raw.contains("7003"),
                    "ES 查询必须显式带 sku 条件（空集合会退化成 match_all）：" + raw);
        }
    }

    @Test
    @DisplayName("没有可查询商品：显式 404，不退化成不带 sku 的 match_all")
    void emptyCatalogIsRejected() {
        QueryProperties properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        ProductService empty = new ProductService(new QueryTestSupport.EmptyCatalog(), properties);
        QueryService service = new QueryService(empty, port, properties, new MetricsProperties());

        QueryResolutionException error = assertThrows(QueryResolutionException.class,
                () -> service.openResolved(request(QueryRequest.ALL_PRODUCTS), TODAY));
        assertEquals(404, error.getCode());
        assertTrue(error.getMessage().contains("全部商品"), error.getMessage());
    }

    @Test
    @DisplayName("全部商品：排行按负面增量降序，缺基数排后并标原因，同类对比不再输出")
    void rankingSortsByNegativeDelta() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        port.respond(body -> calls.getAndIncrement() == 0
                ? snapshot(new long[][]{{7001, 40, 10}, {7003, 30, 12}, {9601, 20, 2}},
                           new long[]{7001, 40, 2})
                : snapshot(new long[][]{{7001, 40, 4}, {7003, 30, 8}, {8888, 15, 5}},
                           new long[]{7001, 40, 2}));

        QueryViews.TopicBundle bundle = topicService.topics(request(QueryRequest.ALL_PRODUCTS), TODAY);

        assertEquals(QueryRequest.ALL_PRODUCTS, bundle.scopeMode());
        List<QueryViews.PeerView> peers = bundle.peers();
        assertTrue(peers.isEmpty(), "全局模式不输出同类商品对比，避免与排行抢同一块");

        QueryViews.ProductRankingView ranking = bundle.productRanking();
        assertEquals("DELTA", ranking.mode());
        assertFalse(ranking.truncated());
        assertEquals(4, ranking.rows().size(), "本期桶 + 上期独有的商品都要出现");
        assertEquals("7001", ranking.rows().get(0).sku(), "7001 负面 +6 最大，排第一");
        assertEquals(6L, ranking.rows().get(0).negativeDelta());
        assertEquals(40L, ranking.rows().get(0).total(), "样本量必须随行给出");
        assertEquals("7003", ranking.rows().get(1).sku(), "7003 负面 +4 排第二");
        assertEquals(4L, ranking.rows().get(1).negativeDelta());
        assertEquals("NO_BASELINE", ranking.rows().get(2).compareStatus(),
                "本期有、上期没有：不能当成「上期 0 条」");
        assertNull(ranking.rows().get(2).negativeDelta());
        assertEquals("8888", ranking.rows().get(3).sku(), "上期有、本期没有的商品也要出现");
        assertEquals("NO_CURRENT", ranking.rows().get(3).compareStatus(),
                "本期无桶不等于本期 0 条，必须写明原因");
        assertNull(ranking.rows().get(3).negativeDelta());
    }

    @Test
    @DisplayName("上期一条都没有：只能按本期负面量排序，并标 CURRENT_ONLY")
    void rankingWithoutBaselineIsCurrentOnly() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        port.respond(body -> calls.getAndIncrement() == 0
                ? snapshot(new long[][]{{7001, 40, 10}, {7003, 30, 12}}, new long[]{7001, 40, 10})
                : snapshot(new long[][]{}, new long[]{7001, 40, 10}));

        QueryViews.TopicBundle bundle = topicService.topics(request(QueryRequest.ALL_PRODUCTS), TODAY);

        QueryViews.ProductRankingView ranking = bundle.productRanking();
        assertEquals("CURRENT_ONLY", ranking.mode());
        assertEquals("7003", ranking.rows().get(0).sku(), "无基线时按本期负面量降序");
        assertEquals("NO_BASELINE", ranking.rows().get(0).compareStatus());
        assertTrue(ranking.note().contains("不能据此判断"), ranking.note());
    }

    // ------------------------------------------------------------------ 夹具

    private QueryRequest request(String scopeMode) {
        return new QueryRequest("ds:美妆:official", null, null, null, null, List.of(),
                LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of("T", "C", "N", "N/T", "PSI"), List.of(), null, false, null, null, "req-all", scopeMode);
    }

    /** 本期/上期聚合：sku 桶按 rows = {sku,total,negative} 生成，overall 取合计。 */
    private ObjectNode snapshot(long[][] rows, long[] byDay) {
        ObjectNode response = emptyResponse();
        long total = 0;
        long negative = 0;
        for (long[] row : rows) {
            total += row[1];
            negative += row[2];
        }
        ((ObjectNode) response.get("hits")).putObject("total").put("value", total);
        ObjectNode aggs = (ObjectNode) response.get("aggregations");
        long positive = Math.max(total - negative, 0);
        aggs.putObject("confirmed").put("doc_count", positive + negative);
        aggs.putObject("negative").put("doc_count", negative);
        var sentiment = aggs.putObject("sentiment").putArray("buckets");
        sentiment.addObject().put("key", 1).put("doc_count", positive);
        sentiment.addObject().put("key", -1).put("doc_count", negative);
        aggs.putObject("kNeg").put("doc_count", negative);
        aggs.putObject("tagged").put("doc_count", total);
        aggs.putObject("tagHit").put("doc_count", negative);
        aggs.putObject("watermark").put("value", 1764000000000L);

        ObjectNode day = aggs.putObject("byDay").putArray("buckets").addObject();
        day.put("key_as_string", "2026-11-24");
        day.put("doc_count", byDay[1]);
        day.putObject("confirmed").put("doc_count", byDay[1]);
        day.putObject("negative").put("doc_count", byDay[2]);

        ObjectNode platform = aggs.putObject("platforms").putArray("buckets").addObject();
        platform.put("key", "douyin");
        platform.put("doc_count", total);
        platform.putObject("negative").put("doc_count", negative);

        aggs.putObject("tags").putObject("leaf").putObject("byId").putArray("buckets");

        var bySku = aggs.putObject("bySku").putArray("buckets");
        for (long[] row : rows) {
            ObjectNode bucket = bySku.addObject();
            bucket.put("key", String.valueOf(row[0]));
            bucket.put("doc_count", row[1]);
            bucket.putObject("negative").put("doc_count", row[2]);
        }
        return response;
    }
}
