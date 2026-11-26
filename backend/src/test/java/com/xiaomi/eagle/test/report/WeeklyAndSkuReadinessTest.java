package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.report.DataReadinessService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 整周与商品日报的范围核对。
 *
 * <p>两条都是「看起来就绪、实际不齐」的坑：
 * <ul>
 *   <li>周报只看了水位或只看某一天，6 天数据也能发布成「周报」；</li>
 *   <li>商品日报拿全数据集条数当商品条数，报告里的样本量和证据对不上。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:weeklyreadiness;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.min-sample=2"})
class WeeklyAndSkuReadinessTest {

    private static final LocalDate WEEK_START = LocalDate.of(2026, 11, 9);
    private static final LocalDate WEEK_END = LocalDate.of(2026, 11, 15);

    @Autowired
    DataReadinessService readinessService;
    @Autowired
    CommentRepository commentRepository;
    @Autowired
    ReviewImportBatchRepository batchRepository;
    @Autowired
    DatasetVersionRepository datasetVersionRepository;

    @BeforeEach
    void seed() {
        commentRepository.deleteAll();
        batchRepository.deleteAll();
        datasetVersionRepository.deleteAll();

        DatasetVersion dataset = new DatasetVersion();
        dataset.setIndustry("测试行业");
        dataset.setSimulated(Boolean.FALSE);
        dataset.setDatasetVersion("import-v1");
        dataset.setCompleted(Boolean.TRUE);
        dataset.setCommentCount(0L);
        dataset.setStartDate(WEEK_START.minusWeeks(1));
        dataset.setEndDate(WEEK_END.plusDays(2));
        dataset.setImportedAt(LocalDateTime.now());
        datasetVersionRepository.save(dataset);
    }

    /** 周报缺一天就等，且必须说出缺的是哪天。 */
    @Test
    void weeklyWaitsForTheMissingDay() {
        batch(WEEK_START, WEEK_END.minusDays(1));
        commentRepository.save(comment("d-1", WEEK_START, "测试商品", batchNo(WEEK_START, WEEK_END.minusDays(1))));

        ReportModels.Readiness readiness = readinessService.check(weekly());

        assertFalse(readiness.ready());
        assertEquals("IMPORT_BATCH", readiness.blocking());
        assertTrue(readiness.note().contains(WEEK_END.toString()), readiness.note());
        assertEquals("MISSING", readiness.credential().coveredWindows().get("day:" + WEEK_END));
        assertEquals("MISSING", readiness.credential().coveredWindows().get("current"));
    }

    /** 补齐最后一天后整周就绪，窗口正好是周一到周日。 */
    @Test
    void weeklyReadyCoversMondayToSunday() {
        batch(WEEK_START, WEEK_END);
        commentRepository.save(comment("d-1", WEEK_START, "测试商品", batchNo(WEEK_START, WEEK_END.minusDays(1))));
        commentRepository.save(comment("d-2", WEEK_END, "测试商品", batchNo(WEEK_START, WEEK_END)));

        ReportModels.Readiness readiness = readinessService.check(weekly());

        assertTrue(readiness.ready(), readiness.note());
        assertEquals(WEEK_START, readiness.credential().windowStart());
        assertEquals(WEEK_END.plusDays(1), readiness.credential().windowEndExclusive());
        assertEquals("COVERED", readiness.credential().coveredWindows().get("current"));
        assertEquals(2L, readiness.credential().dataCount());
    }

    /** 商品日报按商品计数：同一天全盘 8 条，商品 A 只有 3 条。 */
    @Test
    void skuDailyCountsOnlyThatSku() {
        LocalDate day = WEEK_END;
        batch(day, day);
        for (int i = 0; i < 3; i++) {
            commentRepository.save(comment("a-" + i, day, "商品A", batchNo(day, day)));
        }
        for (int i = 0; i < 5; i++) {
            commentRepository.save(comment("b-" + i, day, "商品B", batchNo(day, day)));
        }

        ReportModels.Readiness whole = readinessService.check(daily(day, null, "全盘"));
        ReportModels.Readiness sku = readinessService.check(daily(day, "商品A", "商品A"));

        assertTrue(whole.ready(), whole.note());
        assertEquals(8L, whole.credential().dataCount());
        assertTrue(sku.ready(), sku.note());
        assertEquals(3L, sku.credential().dataCount());
    }

    private ReportModels.ReportScope weekly() {
        return ReportModels.ReportScope.of(ReportModels.WEEKLY, WEEK_END.minusDays(4), "测试行业", false, null);
    }

    private ReportModels.ReportScope daily(LocalDate day, String sku, String scopeKind) {
        return ReportModels.ReportScope.of(ReportModels.DAILY, day, "测试行业", false, sku);
    }

    private static String batchNo(LocalDate from, LocalDate to) {
        return "IMP-" + from + "-" + to;
    }

    private void batch(LocalDate from, LocalDate to) {
        ReviewImportBatch batch = new ReviewImportBatch();
        batch.setBatchNo(batchNo(from, to));
        batch.setDatasetKey("user");
        batch.setDatasetVersion("import-v1");
        batch.setStatus("SUCCESS");
        batch.setFinishedAt(LocalDateTime.now());
        batch.setCoveredStart(from);
        batch.setCoveredEnd(to);
        batch.setTotalRows(1);
        batch.setSuccessRows(1);
        batchRepository.save(batch);
    }

    private Comment comment(String id, LocalDate day, String sku, String batchNo) {
        Comment comment = new Comment();
        comment.setPlatformCommentId(id);
        comment.setContent("内容 " + id);
        comment.setSentiment(-1);
        comment.setSentimentLabel("差评");
        comment.setSku(sku);
        comment.setSource("test");
        comment.setBatchNo(batchNo);
        comment.setPublishTime(day.atTime(10, 0));
        return comment;
    }
}
