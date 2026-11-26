package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import com.xiaomi.eagle.search.es.ReviewDocument;
import com.xiaomi.eagle.search.es.ReviewIndexGateway;
import com.xiaomi.eagle.search.es.ReviewReadScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 ES 实例上的索引与聚合契约（本机 9200 不可用时自动跳过）。
 *
 * <p>覆盖文档的验收点：重复导入只有一条文档、旧版本不覆盖新数据、
 * 一条评论多标签、零点归属、零条可确认、查询与聚合口径一致。
 */
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReviewSearchIntegrationTest {

    private static final String INDEX = "eagle-mvp-reviews-it";
    private static final String ALIAS = "eagle-mvp-reviews-it-read";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 13);

    @Autowired
    private ReviewIndexGateway gateway;
    @Autowired
    private EsReviewSearchPort port;
    @Autowired
    private EsProperties properties;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("eagle.search.es.enabled", () -> "true");
        registry.add("eagle.search.es.index", () -> INDEX);
        registry.add("eagle.search.es.alias", () -> ALIAS);
        registry.add("eagle.search.es.read.search", () -> "true");
        registry.add("eagle.search.es.read.statistics", () -> "true");
        registry.add("eagle.search.es.read.report", () -> "true");
        registry.add("eagle.search.es.refresh-after-write", () -> "true");
    }

    @BeforeAll
    void setUp() {
        try {
            // 每次从干净索引开始：复用上次运行的文档会让 external_gte 把本轮的种子当迟到消息拒绝
            gateway.deleteIndexForTest(INDEX);
            // 先把索引和别名建好：health() 查的是别名，索引还不存在时会 404
            gateway.ensureIndex();
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "本机未运行 Elasticsearch，跳过真实索引测试：" + e.getMessage());
        }
        gateway.refreshQuietly();
        seed();
    }

    @AfterAll
    void tearDown() {
        // 独立索引，不清理也不影响业务别名；留作手工排查
    }

    private void seed() {
        List<ReviewDocument> docs = new ArrayList<>();
        // 11-13：5 条（3 负 / 1 中 / 1 正），两条带标签
        docs.add(doc(1, DAY, LocalDateTime.of(2026, 11, 13, 0, 0, 0), -1, "护肤精华A",
                List.of(tag(41, "外包装负向评价", "NEGATIVE"), tag(51, "漏液负向评价", "NEGATIVE"))));
        docs.add(doc(2, DAY, LocalDateTime.of(2026, 11, 13, 10, 30), -1, "护肤精华A",
                List.of(tag(41, "外包装负向评价", "NEGATIVE"))));
        docs.add(doc(3, DAY, LocalDateTime.of(2026, 11, 13, 23, 59, 59), -1, "护肤精华B",
                List.of(tag(51, "漏液负向评价", "NEGATIVE"))));
        docs.add(doc(4, DAY, LocalDateTime.of(2026, 11, 13, 12, 0), 0, "护肤精华B", List.of()));
        docs.add(doc(5, DAY, LocalDateTime.of(2026, 11, 13, 8, 0), 1, "护肤精华A", List.of()));
        // 11-14 零点：必须只计入 11-14
        docs.add(doc(6, LocalDate.of(2026, 11, 14), LocalDateTime.of(2026, 11, 14, 0, 0, 0), 1,
                "护肤精华A", List.of()));
        // 另一个数据集：不能混进 ds:美妆:demo 的统计
        docs.add(new ReviewDocument(7, "P-7", "ds:其他:user", "其他", false, "护肤精华A",
                null, null, null, null, null, null, -1, "差评", 1,
                LocalDateTime.of(2026, 11, 10, 9, 0), LocalDate.of(2026, 11, 10), "别的数据集", false, false,
                System.currentTimeMillis(), List.of()));
        try {
            gateway.bulkUpsert(docs);
            gateway.refresh();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void duplicateWritesKeepSingleDocumentAndZeroBoundaryIsRespected() {
        // 同一个 ID 重复写：还是一条文档
        try {
            gateway.bulkUpsert(List.of(doc(1, DAY, LocalDateTime.of(2026, 11, 13, 0, 0, 0), -1, "护肤精华A",
                    List.of(tag(41, "外包装负向评价", "NEGATIVE"), tag(51, "漏液负向评价", "NEGATIVE")))));
            gateway.refresh();
        } catch (Exception e) {
            fail(e);
        }
        ReviewReadScope.with(ReviewReadScope.Source.STATISTICS, () -> {
            ViewModels.Overview overview = port.overview(dayQuery());
            assertEquals(5, overview.getTotalComments(), "11-13 只应有 5 条，零点评论不计入前一天");
            assertEquals(3, overview.getBadCount());
            assertEquals(60.0, overview.getBadRate(), 0.01);
            return null;
        });
    }

    @Test
    void lateEventWithOlderVersionDoesNotOverwrite() {
        ReviewDocument current = doc(2, DAY, LocalDateTime.of(2026, 11, 13, 10, 30), -1, "护肤精华A",
                List.of(tag(41, "外包装负向评价", "NEGATIVE")));
        ReviewDocument stale = new ReviewDocument(2, "P-2", "ds:美妆:demo", "美妆", true, "护肤精华A",
                null, null, null, null, null, null, 1, "好评", 5,
                LocalDateTime.of(2026, 11, 13, 10, 30), DAY, "迟到的旧版本", false, false, 1L, List.of());
        try {
            gateway.bulkUpsert(List.of(current));
            ReviewIndexGateway.BulkResult result = gateway.bulkUpsert(List.of(stale));
            gateway.refresh();
            assertEquals(1, result.stale(), "旧版本必须被 external_gte 拒绝");
        } catch (Exception e) {
            fail(e);
        }
        ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> {
            ViewModels.CommentView view = port.detail(2).orElseThrow();
            assertEquals("差评", view.getSentimentLabel());
            return null;
        });
    }

    @Test
    void tagShareUsesDistinctLeafCommentsAndCanExceedHundredPercent() {
        ReviewReadScope.with(ReviewReadScope.Source.STATISTICS, () -> {
            List<ViewModels.FocusPoint> tags = port.focusPoints(dayQuery(), 10);
            ViewModels.FocusPoint wrapping = tags.stream().filter(t -> t.getTagId() == 41L).findFirst().orElseThrow();
            ViewModels.FocusPoint leaking = tags.stream().filter(t -> t.getTagId() == 51L).findFirst().orElseThrow();
            assertEquals(2, wrapping.getTotal(), "包装标签命中 2 条（1 条同时命中漏液）");
            assertEquals(2, leaking.getTotal());
            assertEquals(2, wrapping.getNegativeCount());
            // 分母 = 各标签命中数之和 4，而不是评论数 5
            assertEquals(50.0, wrapping.getRatio(), 0.01);
            assertEquals(100.0, wrapping.getNegativeRatio(), 0.01);
            return null;
        });
    }

    @Test
    void skuRankingAndTrendMatchTheSameWindow() {
        ReviewReadScope.with(ReviewReadScope.Source.STATISTICS, () -> {
            List<ViewModels.RankItem> ranking = port.skuRanking(dayQuery(), 10);
            assertEquals("护肤精华A", ranking.get(0).getName());
            assertEquals(3, ranking.get(0).getTotal());
            assertEquals(2, ranking.get(0).getBadCount());

            MetricQuery trendQuery = dayQuery();
            trendQuery.setPeriod("day");
            List<ViewModels.TrendPoint> trend = port.trend(trendQuery);
            assertEquals(1, trend.size());
            assertEquals("2026-11-13", trend.get(0).getPeriod());
            assertEquals(5, trend.get(0).getTotal());
            assertEquals(3, trend.get(0).getBadCount());
            return null;
        });
    }

    @Test
    void windowReportsZeroOnlyWhenIndexReallyHasNoDocs() {
        ReviewReadScope.with(ReviewReadScope.Source.REPORT, () -> {
            EsReviewSearchPort.Watermark empty = port.window("ds:美妆:demo", LocalDate.of(2026, 12, 1),
                    LocalDate.of(2026, 12, 2), null);
            assertEquals(0, empty.count());
            assertNull(empty.watermark(), "没有文档时水位为空，不能伪造");

            EsReviewSearchPort.Watermark day = port.window("ds:美妆:demo", DAY, DAY.plusDays(1), null);
            assertEquals(5, day.count());
            assertNotNull(day.watermark());
            return null;
        });
    }

    @Test
    void datasetFilterIsolatesOtherDatasets() {
        ReviewReadScope.with(ReviewReadScope.Source.REPORT, () -> {
            // 同一天：本数据集 5 条，别的数据集在这个窗口里 0 条
            assertEquals(5, port.window("ds:美妆:demo", DAY, DAY.plusDays(1), null).count());
            assertEquals(0, port.window("ds:其他:user", DAY, DAY.plusDays(1), null).count());
            // 别的数据集自己的日期：确实有 1 条（说明过滤生效，而不是整体为空）
            assertEquals(1, port.window("ds:其他:user", LocalDate.of(2026, 11, 10),
                    LocalDate.of(2026, 11, 11), null).count());
            return null;
        });
    }

    @Test
    void deleteTombstoneRemovesFromSearchAndAggregates() {
        ReviewDocument extra = doc(99, DAY, LocalDateTime.of(2026, 11, 13, 15, 0), -1, "护肤精华C",
                List.of(tag(41, "外包装负向评价", "NEGATIVE")));
        try {
            long before = ReviewReadScope.with(ReviewReadScope.Source.REPORT,
                    () -> port.window("ds:美妆:demo", DAY, DAY.plusDays(1), null).count());
            gateway.bulkUpsert(List.of(extra));
            gateway.refresh();
            assertEquals(before + 1, ReviewReadScope.with(ReviewReadScope.Source.REPORT,
                    () -> port.window("ds:美妆:demo", DAY, DAY.plusDays(1), null).count()));

            gateway.bulkDelete(List.of(ReviewDocument.tombstone(99, "ds:美妆:demo",
                    System.currentTimeMillis() * 1000 + 999)));
            gateway.refresh();
            assertEquals(before, ReviewReadScope.with(ReviewReadScope.Source.REPORT,
                    () -> port.window("ds:美妆:demo", DAY, DAY.plusDays(1), null).count()));
            assertTrue(ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () -> port.detail(99)).isEmpty(),
                    "删除后详情不可见，聚合也已扣除");
        } catch (Exception e) {
            fail(e);
        }
    }

    private MetricQuery dayQuery() {
        MetricQuery query = new MetricQuery();
        query.setStartDate(DAY);
        query.setEndDate(DAY);
        return query;
    }

    private ReviewDocument doc(long id, LocalDate day, LocalDateTime publishTime, int sentiment, String sku,
                               List<ReviewDocument.TagRef> tags) {
        return new ReviewDocument(id, "P-" + id, "ds:美妆:demo", "美妆", true, sku, null, null, null, null,
                "产品", "demo", sentiment, sentiment < 0 ? "差评" : sentiment == 0 ? "中评" : "好评", null,
                publishTime, day, "评论正文 " + id, false, false, System.currentTimeMillis() * 1000 + id, tags);
    }

    private ReviewDocument.TagRef tag(long id, String name, String polarity) {
        return new ReviewDocument.TagRef(id, name, 4, polarity, "产品 / 包装 / 外包装 / " + name);
    }
}
