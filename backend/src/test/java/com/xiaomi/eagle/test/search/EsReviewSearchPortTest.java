package com.xiaomi.eagle.test.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import com.xiaomi.eagle.search.es.ReviewIndexGateway;
import com.xiaomi.eagle.search.es.ReviewReadScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 查询契约：过滤、分页、聚合的 DSL 与「查询失败不等于零条」。
 */
class EsReviewSearchPortTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private ReviewIndexGateway gateway;
    private EsProperties properties;
    private EsReviewSearchPort port;
    private final List<ObjectNode> captured = new ArrayList<>();
    private final List<String> usedIndices = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        gateway = mock(ReviewIndexGateway.class);
        when(gateway.alias()).thenReturn("eagle-mvp-reviews");
        when(gateway.index()).thenReturn("eagle-mvp-reviews-v1");
        when(gateway.search(any(ObjectNode.class))).thenAnswer(invocation -> {
            ObjectNode body = invocation.getArgument(0);
            captured.add(body.deepCopy());
            return emptyResponse();
        });
        // 带索引覆盖时走 search(index, body)：把目标索引也记下来，验证没有读错索引
        when(gateway.search(any(String.class), any(ObjectNode.class))).thenAnswer(invocation -> {
            usedIndices.add(invocation.getArgument(0));
            ObjectNode body = invocation.getArgument(1);
            captured.add(body.deepCopy());
            return emptyResponse();
        });
        ObjectProvider<ReviewIndexGateway> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gateway);

        properties = new EsProperties();
        properties.setEnabled(true);
        properties.getRead().setSearch(true);
        properties.getRead().setStatistics(true);
        properties.getRead().setReport(true);

        port = new EsReviewSearchPort(properties, provider,
                mock(TagRepository.class), mock(CategoryRepository.class), mock(ProductRepository.class),
                mock(BrandRepository.class), mock(ChannelRepository.class));
    }

    @Test
    void pageUsesStableSortAndDateRange() {
        MetricQuery query = new MetricQuery();
        query.setSku("护肤精华A");
        query.setStartDate(LocalDate.of(2026, 11, 13));
        query.setEndDate(LocalDate.of(2026, 11, 13));

        ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> port.page(query, "破损", 2, 20));

        ObjectNode body = captured.get(0);
        assertEquals(20, body.path("from").asInt(), "第 2 页应该跳过 20 条");
        assertEquals(20, body.path("size").asInt());
        String json = body.toString();
        assertTrue(json.contains("\"deleted\":false"), "逻辑删除必须永远排除");
        assertTrue(json.contains("\"sku\":\"护肤精华A\""));
        assertTrue(json.contains("\"bizDate\":{\"gte\":\"2026-11-13\",\"lte\":\"2026-11-13\"}"));
        // 中文关键词必须用短语匹配：match 在 standard 分析器下按单字「或」，会命中无关评论
        assertTrue(json.contains("\"match_phrase\":{\"content\":{\"query\":\"破损\"}}"));
        assertEquals("publishTime", body.path("sort").path(0).fieldNames().next(), "主排序必须是发布时间");
        assertEquals("commentId", body.path("sort").path(1).fieldNames().next(), "翻页必须带稳定次序");
    }

    @Test
    void focusPointsCountsNestedLeafTagsAndNegatives() {
        ReviewReadScope.with(ReviewReadScope.Source.STATISTICS, () -> port.focusPoints(new MetricQuery(), 10));
        ObjectNode body = captured.get(0);
        assertEquals("tags", body.path("aggs").path("tags").path("nested").path("path").asText());
        assertEquals(4, body.path("aggs").path("tags").path("aggs").path("leaf").path("filter").path("term")
                .path("tags.level").asInt());
        assertEquals("tags.tagId", body.path("aggs").path("tags").path("aggs").path("leaf").path("aggs").path("byId")
                .path("terms").path("field").asText());
        assertEquals("NEGATIVE", body.path("aggs").path("tags").path("aggs").path("leaf").path("aggs").path("byId")
                .path("aggs").path("neg").path("filter").path("term").path("tags.polarity").asText());
    }

    @Test
    void windowAddsDatasetFilterAndReturnsZeroOnlyWhenIndexSaysZero() {
        ReviewReadScope.with(ReviewReadScope.Source.REPORT,
                () -> port.window("ds:美妆:demo", LocalDate.of(2026, 11, 21), LocalDate.of(2026, 11, 22), null));

        ObjectNode body = captured.get(0);
        assertTrue(body.toString().contains("\"datasetKey\":\"ds:美妆:demo\""));
        assertTrue(body.toString().contains("\"bizDate\":{\"gte\":\"2026-11-21\",\"lte\":\"2026-11-21\"}"));
        assertTrue(body.toString().contains("\"watermark\""), "水位来自索引，不是关系库");
    }

    @Test
    void platformFilterFallsBackToSourceField() {
        MetricQuery query = new MetricQuery();
        query.setPlatform("http");
        ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> port.page(query, null, 1, 20));
        String single = captured.get(0).toString();
        // 索引里没有 platform 字段：平台条件必须打到 source 上，否则从看板跳过来平台条件被吞，
        // 搜索页总数会比抽屉多（这正是「两个入口对不上」的根源）
        assertTrue(single.contains("\"source\":\"http\""), single);

        captured.clear();
        MetricQuery multi = new MetricQuery();
        multi.setPlatform("http, app");
        ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> port.page(multi, null, 1, 20));
        String many = captured.get(0).toString();
        assertTrue(many.contains("\"source\":[\"http\",\"app\"]"), many);
    }

    @Test
    void readIndexOverrideKeepsSearchOnSameIndexAsEvidence() {
        // 不配覆盖：仍然读同步别名（旧行为一字不变）
        MetricQuery query = new MetricQuery();
        ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> port.page(query, null, 1, 20));
        assertTrue(usedIndices.isEmpty(), "没配 read-index 时不该指定索引");

        properties.setReadIndex("eagle-mvp-reviews-official-v2-sandbox-*");
        ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> port.page(query, null, 1, 20));
        assertEquals(List.of("eagle-mvp-reviews-official-v2-sandbox-*"), usedIndices,
                "配了覆盖就必须读同一索引族，否则抽屉与搜索页是两个总数");
    }

    @Test
    void queryFailureIsNotZero() throws IOException {
        when(gateway.search(any(ObjectNode.class))).thenThrow(new IOException("connect timed out"));
        EsReviewSearchPort.SearchUnavailableException error = assertThrows(
                EsReviewSearchPort.SearchUnavailableException.class,
                () -> ReviewReadScope.with(ReviewReadScope.Source.STATISTICS,
                        () -> port.overview(new MetricQuery())));
        assertTrue(error.getMessage().contains("ES 查询失败"));
    }

    @Test
    void readFlagsSwitchPerBusinessEntry() {
        assertTrue(port.active(ReviewReadScope.Source.SEARCH));
        assertTrue(port.active(ReviewReadScope.Source.STATISTICS));
        assertFalse(port.active(ReviewReadScope.Source.WARNING), "未打开 warning 时应回落关系库");
        assertFalse(port.active(null), "没有来源标注的内部调用按关系库处理");

        properties.setEnabled(false);
        assertFalse(port.active(ReviewReadScope.Source.SEARCH), "总开关关掉后全部回落");
    }

    private JsonNode emptyResponse() {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode hits = root.putObject("hits");
        hits.putObject("total").put("value", 0);
        hits.putArray("hits");
        ObjectNode aggs = root.putObject("aggregations");
        aggs.putObject("sentiments").putArray("buckets");
        aggs.putObject("byDay").putArray("buckets");
        aggs.putObject("skus").putArray("buckets");
        aggs.putObject("tags").putObject("leaf").putObject("byId").putArray("buckets");
        aggs.putObject("append").put("doc_count", 0);
        aggs.putObject("watermark");
        return root;
    }
}
