package com.xiaomi.eagle.test.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.EvidenceCriteria;
import com.xiaomi.eagle.query.EvidenceService;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeCatalog;
import static com.xiaomi.eagle.test.query.QueryTestSupport.FakeSearchPort;
import static com.xiaomi.eagle.test.query.QueryTestSupport.emptyResponse;
import static com.xiaomi.eagle.test.query.QueryTestSupport.obj;
import static com.xiaomi.eagle.test.query.QueryTestSupport.withHits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 证据测试：继承同一 scope + 追加条件 + 版本与指标一致 + 缺失不伪造。
 */
class EvidenceScopeTest {

    private static final String PREFIX = "eagle-mvp-reviews-official-v2-sandbox";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private QueryProperties properties;
    private FakeSearchPort port;
    private QueryService queryService;
    private MetricService metricService;
    private EvidenceService evidenceService;

    @BeforeEach
    void setUp() {
        properties = new QueryProperties();
        properties.setIndexPrefix("eagle-mvp-reviews-official-v2");
        properties.setSandbox(true);
        port = new FakeSearchPort().withIndex(PREFIX + "-202611");
        MetricsProperties metricsProperties = new MetricsProperties();
        queryService = new QueryService(new ProductService(new FakeCatalog(), properties), port,
                properties, metricsProperties);
        metricService = new MetricService(queryService, metricsProperties);
        evidenceService = new EvidenceService(queryService);
    }

    @Test
    @DisplayName("证据继承数据集/sku/publishTime，只追加情感与标签，不另开口径")
    void inheritsScopeAndAppendsFilters() {
        port.respondWith(hits(evidenceDoc()));
        QueryContext context = context();

        EvidenceService.EvidencePage page = evidenceService.find(context,
                EvidenceCriteria.of("N", List.of(11L), null, null, 1, 10), "l6-same");

        JsonNode query = port.lastBody().path("query");
        assertEquals("ds:美妆:official", termValue(query, "datasetKey"));
        assertEquals(List.of("7001"), termsValue(query, "sku"));
        assertEquals(context.scope().range().startEpochMillis(), publishTimeRange(query).path("gte").asLong());
        assertEquals(context.scope().range().endEpochMillis(), publishTimeRange(query).path("lt").asLong());
        assertEquals("-1", impliedTermValue(query, "sentiment"), "N 的证据必须都是负面");
        assertTrue(nestedTagIds(query).contains(11L), "标签条件要下推到 nested 查询");

        assertEquals(QueryDataStatus.OK, page.status());
        assertEquals("l6-same", page.resultVersion());
        assertEquals(1, page.items().size());
        assertEquals(555L, page.items().get(0).commentId());
        assertEquals("official-555", page.items().get(0).officialKey());
        assertEquals(LocalDateTime.of(2026, 11, 20, 10, 15, 30), page.items().get(0).publishTime());
        assertTrue(page.items().get(0).hitTagIds().contains(11L));
        assertEquals(1, port.searchCalls());
    }

    @Test
    @DisplayName("证据与指标共用同一 resultVersion（同屏数字可对账）")
    void sharesResultVersionWithMetrics() {
        port.respondWith(hits(evidenceDoc()));
        QueryContext context = context();
        MetricModels.MetricComputation computation = metricService.compute(context,
                new MetricService.MetricRequest(List.of("T", "N"), List.of(), "day", false, false));

        EvidenceService.EvidencePage page = evidenceService.find(context,
                EvidenceCriteria.of("N", List.of(), null, null, 1, 10),
                computation.snapshot().resultVersion());

        assertEquals(computation.snapshot().resultVersion(), page.resultVersion());
        assertTrue(page.resultVersion().startsWith("l6-"));
    }

    @Test
    @DisplayName("索引缺失时证据是 DATA_MISSING，items 为空但不假装「没有差评」")
    void missingIndexPropagates() {
        port.withoutIndex(PREFIX + "-202611");
        QueryContext context = context();

        EvidenceService.EvidencePage page = evidenceService.find(context,
                EvidenceCriteria.of("N", List.of(), null, null, 1, 10), "l6-x");

        assertEquals(QueryDataStatus.DATA_MISSING, page.status());
        assertTrue(page.items().isEmpty());
        assertEquals(0, port.searchCalls());
        assertFalse(page.reasons().isEmpty());
    }

    @Test
    @DisplayName("关键词追加 match_phrase，不污染公共过滤")
    void keywordAppendsMatchPhrase() {
        port.respondWith(hits(evidenceDoc()));
        QueryContext context = context();

        evidenceService.find(context, EvidenceCriteria.of("T", List.of(), null, "太干", 1, 10), "l6-x");

        JsonNode must = port.lastBody().path("query").path("bool").path("must");
        assertEquals("太干", must.path("match_phrase").path("content").path("query").asText());
    }

    @Test
    @DisplayName("K 的证据额外要求四级标签（负面 + 有叶子标签）")
    void completeTagNegativeRequiresLeafTag() {
        port.respondWith(hits(evidenceDoc()));
        QueryContext context = context();

        evidenceService.find(context, EvidenceCriteria.of("K", List.of(), null, null, 1, 10), "l6-x");

        assertTrue(hasLeafTagFilter(port.lastBody().path("query")), "K 必须要求 tags.level=4");
    }

    // ------------------------------------------------------------------ 夹具

    private QueryContext context() {
        return queryService.open(new QueryRequest(null, "7001", null, null, null, List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25), null, null, "day",
                List.of(), List.of(), null, null, null, null, null, null), TODAY);
    }

    private ObjectNode hits(JsonNode... docs) {
        return withHits(emptyResponse(), docs);
    }

    private JsonNode evidenceDoc() {
        ObjectNode doc = obj();
        doc.putObject("_source")
                .put("commentId", 555)
                .put("officialKey", "official-555")
                .put("resultVersion", 3)
                .put("sku", "7001")
                .put("source", "douyin")
                .put("sentiment", -1)
                .put("sentimentLabel", "NEGATIVE")
                .put("publishTime", "2026-11-20T10:15:30")
                .put("content", "太干了，起皮");
        var tags = ((ObjectNode) doc.get("_source")).putArray("tags");
        tags.addObject().put("tagId", 11).put("name", "太干").put("level", 4)
                .put("polarity", "NEGATIVE").put("path", "肤感>太干");
        return doc;
    }

    private JsonNode filters(JsonNode query) {
        return query.path("bool").path("filter");
    }

    private String termValue(JsonNode query, String field) {
        for (JsonNode filter : filters(query)) {
            if (filter.has("term") && filter.path("term").has(field)) {
                return filter.path("term").path(field).asText();
            }
        }
        return null;
    }

    /** sentiment 可能出现在 filter 的 term 里；返回其原始文本（-1 与 "-1" 都接受）。 */
    private String impliedTermValue(JsonNode query, String field) {
        for (JsonNode filter : filters(query)) {
            if (filter.has("term") && filter.path("term").has(field)) {
                return filter.path("term").path(field).asText();
            }
        }
        throw new AssertionError("缺少 " + field + " 过滤：" + query);
    }

    private List<String> termsValue(JsonNode query, String field) {
        for (JsonNode filter : filters(query)) {
            if (filter.has("terms") && filter.path("terms").has(field)) {
                List<String> values = new ArrayList<>();
                filter.path("terms").path(field).forEach(node -> values.add(node.asText()));
                return values;
            }
        }
        return List.of();
    }

    private List<Long> nestedTagIds(JsonNode query) {
        List<Long> ids = new ArrayList<>();
        for (JsonNode filter : filters(query)) {
            if (!filter.has("nested")) {
                continue;
            }
            JsonNode terms = filter.path("nested").path("query").path("terms");
            if (terms.has("tags.tagId")) {
                terms.path("tags.tagId").forEach(node -> ids.add(node.asLong()));
            }
        }
        return ids;
    }

    private boolean hasLeafTagFilter(JsonNode query) {
        for (JsonNode filter : filters(query)) {
            if (filter.has("nested")
                    && filter.path("nested").path("query").path("term").has("tags.level")) {
                return true;
            }
        }
        return false;
    }

    private JsonNode publishTimeRange(JsonNode query) {
        for (JsonNode filter : filters(query)) {
            if (filter.has("range") && filter.path("range").has("publishTime")) {
                return filter.path("range").path("publishTime");
            }
        }
        throw new AssertionError("公共过滤里必须有 publishTime range：" + query);
    }
}
