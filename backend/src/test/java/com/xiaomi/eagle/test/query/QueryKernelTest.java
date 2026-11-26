package com.xiaomi.eagle.test.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.ProductResolution;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryRequest;
import com.xiaomi.eagle.query.QueryResolutionException;
import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeCatalog;
import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeSearchPort;
import static com.xiaomi.eagle.test.query.QueryTestSupport.emptyResponse;
import static com.xiaomi.eagle.test.query.QueryTestSupport.json;
import static com.xiaomi.eagle.test.query.QueryTestSupport.obj;
import static com.xiaomi.eagle.test.query.QueryTestSupport.withHits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 查询内核测试：月份路由 / 左闭右开 / 默认窗口 / 分片失败 / 索引缺失 / 深分页 PIT / 商品歧义。
 *
 * <p>全部走假端口，不连真 ES——这些契约（索引拼装、边界、状态）如果只在联调时验，
 * 任何一次 ES 版本升级或索引改名都会静默破坏口径。
 */
class QueryKernelTest {

    private static final String PREFIX = "eagle-mvp-reviews-official-v2-sandbox";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private QueryProperties properties;
    private FakeSearchPort port;
    private QueryService queryService;

    @BeforeEach
    void setUp() {
        properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        properties.setSeries(java.util.Map.of("星耀系列", List.of("7001", "7003")));
        port = new FakeSearchPort();
        queryService = new QueryService(new ProductService(new FakeCatalog(), properties), port,
                properties, new MetricsProperties());
    }

    @Test
    @DisplayName("跨月查询把两个月度索引拼进同一个请求")
    void routesAcrossMonthBoundary() {
        port.withIndex(PREFIX + "-202610").withIndex(PREFIX + "-202611");
        QueryContext context = queryService.open(request("7001", "2026-10-30", "2026-11-03"), TODAY);

        SearchView view = context.searchView();
        assertEquals(List.of(PREFIX + "-202610", PREFIX + "-202611"), view.targets());
        assertTrue(view.missingIndices().isEmpty());
        assertEquals(2, view.months().size());

        queryService.search(context, emptyResponse());
        assertEquals(List.of(PREFIX + "-202610", PREFIX + "-202611"), port.searchTargets().get(0));
    }

    @Test
    @DisplayName("时间区间左闭右开：gte 起点 + lt 终点，相邻区间不重叠也不留缝")
    void usesHalfOpenRange() {
        port.withIndex(PREFIX + "-202611");
        QueryContext context = queryService.open(request("7001", "2026-11-18", "2026-11-25"), TODAY);

        JsonNode range = publishTimeRange(queryService.baseQuery(context.scope()));
        assertEquals(context.scope().range().startEpochMillis(), range.path("gte").asLong());
        assertEquals(context.scope().range().endEpochMillis(), range.path("lt").asLong());
        assertTrue(range.path("gt").isMissingNode(), "不允许用 gt，否则起点那一毫秒会被漏掉");
        assertEquals(LocalDateTime.of(2026, 11, 25, 0, 0).atZone(QueryTimeRange.ZONE).toInstant().toEpochMilli(),
                range.path("lt").asLong());

        // 左闭右开的连续性：下一段 gte == 本段 lt，既不重复计边界也不漏一天
        QueryTimeRange next = new QueryTimeRange(LocalDateTime.of(2026, 11, 25, 0, 0),
                LocalDateTime.of(2026, 11, 26, 0, 0));
        assertEquals(range.path("lt").asLong(), next.startEpochMillis());
    }

    @Test
    @DisplayName("默认最近 7 个完整自然日且不含今天")
    void defaultsToLastSevenFullDaysExcludingToday() {
        QueryRequest request = new QueryRequest(null, "7001", null, null, null, List.of(),
                null, null, null, null, "day", List.of(), List.of(), null, null, null, null, null, null);
        QueryTimeRange range = request.resolveRange(TODAY, properties);

        assertEquals(LocalDateTime.of(2026, 11, 18, 0, 0), range.fromInclusive());
        assertEquals(LocalDateTime.of(2026, 11, 25, 0, 0), range.toExclusive());
        assertEquals(7, range.days());
        assertFalse(range.fromInclusive().toLocalDate().equals(TODAY), "今天仍在写入，不能纳入默认窗口");
        assertEquals(7, range.daysList().size());
    }

    @Test
    @DisplayName("分片失败返回 DEGRADED 并带原因，不当成完整结果")
    void marksDegradedOnShardFailure() {
        port.withIndex(PREFIX + "-202611");
        port.respondWith(json("{\"timed_out\":false,\"_shards\":{\"failed\":2,\"total\":5},"
                + "\"hits\":{\"total\":{\"value\":40},\"hits\":[]}}"));
        QueryContext context = queryService.open(request("7001", "2026-11-18", "2026-11-25"), TODAY);

        QueryService.QueryOutcome outcome = queryService.search(context, emptyResponse());
        assertEquals(QueryDataStatus.DEGRADED, outcome.status());
        assertTrue(outcome.reasons().stream().anyMatch(r -> r.contains("分片失败")));
        assertNotNull(outcome.response());
    }

    @Test
    @DisplayName("预期月份索引缺失返回 DATA_MISSING，不返回 0 条")
    void reportsDataMissingWhenIndexAbsent() {
        QueryContext context = queryService.open(request("7001", "2026-11-18", "2026-11-25"), TODAY);
        assertEquals(List.of(PREFIX + "-202611"), context.searchView().missingIndices());

        QueryService.QueryOutcome outcome = queryService.search(context, emptyResponse());
        assertEquals(QueryDataStatus.DATA_MISSING, outcome.status());
        assertNull(outcome.response());
        assertTrue(outcome.reasons().get(0).contains("预期索引不存在"));
        assertEquals(0, port.searchCalls(), "索引缺失时不该发出空查询");
    }

    @Test
    @DisplayName("深分页走 PIT + search_after，并在成功后释放 PIT")
    void deepPageReleasesPitOnSuccess() {
        properties.setDeepPageThreshold(20);
        properties.setMaxPageSize(10);
        queryService = new QueryService(new ProductService(new FakeCatalog(), properties), port,
                properties, new MetricsProperties());
        port.withIndex(PREFIX + "-202611");
        port.respond(body -> withHits(emptyResponse(), hit(1764000000000L, 1L), hit(1764000001000L, 2L)));
        QueryContext context = queryService.open(request("7001", "2026-11-18", "2026-11-25"), TODAY);

        QueryService.QueryPageResult result = queryService.page(context, obj(), 3, 10);

        assertEquals(QueryDataStatus.OK, result.status());
        assertEquals(1, port.openedPits().size());
        assertEquals(List.of(port.openedPits().get(0)), port.closedPits());
        assertEquals(port.openedPits().get(0), port.lastBody().path("pit").path("id").asText());
        assertTrue(port.lastBody().has("search_after"), "第 3 页必须带 search_after，不能靠 from 跳");
        assertEquals(0, port.lastBody().path("from").asInt(0));
    }

    @Test
    @DisplayName("深分页中途失败也释放 PIT（finally 路径）")
    void deepPageReleasesPitOnFailure() {
        properties.setDeepPageThreshold(20);
        properties.setMaxPageSize(10);
        queryService = new QueryService(new ProductService(new FakeCatalog(), properties), port,
                properties, new MetricsProperties());
        port.withIndex(PREFIX + "-202611").failingAfterPit();
        port.respond(body -> withHits(emptyResponse(), hit(1764000000000L, 1L)));
        QueryContext context = queryService.open(request("7001", "2026-11-18", "2026-11-25"), TODAY);

        QueryService.QueryPageResult result = queryService.page(context, obj(), 3, 10);

        assertEquals(QueryDataStatus.FAILED, result.status());
        assertEquals(1, port.openedPits().size());
        assertEquals(1, port.closedPits().size());
        assertEquals(port.openedPits().get(0), port.closedPits().get(0));
    }

    @Test
    @DisplayName("别名指向多个 sku 时返回歧义与真实候选，不猜一个")
    void refusesToGuessAmbiguousAlias() {
        QueryRequest ambiguous = new QueryRequest(null, null, null, null, "双星套装", List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of(), List.of(), null, null, null, null, null, null);
        port.withIndex(PREFIX + "-202611");

        QueryResolutionException error = assertThrows(QueryResolutionException.class,
                () -> queryService.open(ambiguous, TODAY));
        assertEquals(409, error.getCode());
        assertEquals(ProductResolution.Status.AMBIGUOUS, error.resolution().status());
        assertEquals(2, error.resolution().candidates().size());
        assertTrue(error.resolution().candidates().stream().anyMatch(c -> "7001".equals(c.sku())));
        assertTrue(error.resolution().candidates().stream().anyMatch(c -> "7003".equals(c.sku())));
    }

    @Test
    @DisplayName("下架商品仍可查历史，只做 historical 标注（status 不参与过滤）")
    void keepsHistoricalSkuQueryable() {
        port.withIndex(PREFIX + "-202611");
        QueryService.Opened opened = queryService.openResolved(request("7003", "2026-11-18", "2026-11-25"), TODAY);

        assertEquals(List.of("7003"), opened.context().scope().skus());
        assertTrue(opened.resolution().skus().get(0).historical());
        assertEquals("已下架", opened.resolution().skus().get(0).status());
    }

    @Test
    @DisplayName("超过最长范围直接拒绝，不静默截断")
    void rejectsRangeLongerThanBudget() {
        properties.setMaxRangeDays(7);
        queryService = new QueryService(new ProductService(new FakeCatalog(), properties), port,
                properties, new MetricsProperties());
        port.withIndex(PREFIX + "-202611");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> queryService.open(request("7001", "2026-09-01", "2026-11-25"), TODAY));
        assertTrue(error.getMessage().contains("超过上限"));
    }

    private QueryRequest request(String sku, String from, String to) {
        return new QueryRequest(null, sku, null, null, null, List.of(),
                LocalDate.parse(from), LocalDate.parse(to), null, null, "day",
                List.of(), List.of(), null, null, null, null, null, null);
    }

    private JsonNode publishTimeRange(JsonNode query) {
        for (JsonNode filter : query.path("bool").path("filter")) {
            if (filter.has("range") && filter.path("range").has("publishTime")) {
                return filter.path("range").path("publishTime");
            }
        }
        throw new AssertionError("公共过滤里必须有 publishTime range：" + query);
    }

    private JsonNode hit(long epochMillis, long commentId) {
        var node = obj();
        node.putObject("_source").put("commentId", commentId);
        node.putArray("sort").add(epochMillis).add(commentId);
        return node;
    }
}
