package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.report.DataReadinessService;
import com.xiaomi.eagle.report.ReportJob;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
import com.xiaomi.eagle.report.ReportVersionRepository;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ① 就绪检查必须绑定「目标日期 + 目标数据集」。
 *
 * <p>这几条是旧实现的真实漏洞：只完成昨天的批次会让今天的日报开跑；别的数据集的成功批次能放行；
 * 缺覆盖却按「零评论」发布。全部用隔离数据验证，不依赖演示数据集。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportreadiness;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.analysis-attempts=1",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.min-sample=2",
        "eagle.report.max-wait-seconds=600"})
class DataReadinessServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 14);
    private static final LocalDate YESTERDAY = TODAY.minusDays(1);

    @Autowired
    DataReadinessService readinessService;
    @Autowired
    ReportJobService jobService;
    @Autowired
    CommentRepository commentRepository;
    @Autowired
    DatasetVersionRepository datasetVersionRepository;
    @Autowired
    ReviewImportBatchRepository batchRepository;
    @Autowired
    ReportSnapshotRepository snapshotRepository;
    @Autowired
    com.xiaomi.eagle.report.ReportJobRepository jobRepository;
    @Autowired
    ReportVersionRepository versionRepository;

    @BeforeEach
    void seed() {
        snapshotRepository.deleteAll();
        versionRepository.deleteAll();
        commentRepository.deleteAll();
        batchRepository.deleteAll();
        datasetVersionRepository.deleteAll();

        DatasetVersion dataset = new DatasetVersion();
        dataset.setIndustry("测试行业");
        dataset.setSimulated(Boolean.FALSE);
        dataset.setDatasetVersion("import-v1");
        dataset.setCompleted(Boolean.TRUE);
        dataset.setCommentCount(0L);
        dataset.setStartDate(YESTERDAY);
        dataset.setEndDate(TODAY);
        dataset.setImportedAt(LocalDateTime.now());
        datasetVersionRepository.save(dataset);
    }

    private ReportModels.ReportScope scope(LocalDate day) {
        return ReportModels.ReportScope.of(ReportModels.DAILY, day, "测试行业", false, null);
    }

    private ReviewImportBatch batch(String datasetKey, String no, LocalDate from, LocalDate to) {
        ReviewImportBatch batch = new ReviewImportBatch();
        batch.setBatchNo(no);
        batch.setDatasetKey(datasetKey);
        batch.setDatasetVersion("import-v1");
        batch.setStatus("SUCCESS");
        batch.setFinishedAt(LocalDateTime.now());
        batch.setCoveredStart(from);
        batch.setCoveredEnd(to);
        batch.setTotalRows(1);
        batch.setSuccessRows(1);
        return batchRepository.save(batch);
    }

    /** 只完成昨天的批次：今天的日报必须继续等，并说明等哪一天、哪个数据集。 */
    @Test
    void doesNotStartTodayWhenOnlyYesterdayBatchFinished() {
        batch("user", "IMP-yesterday", YESTERDAY, YESTERDAY);
        commentRepository.save(comment("y-1", YESTERDAY, "IMP-yesterday"));

        ReportModels.Readiness today = readinessService.check(scope(TODAY));
        assertFalse(today.ready());
        assertEquals("IMPORT_BATCH", today.blocking());
        assertNotNull(today.credential());
        assertEquals("MISSING", today.credential().coveredWindows().get("current"));
        assertTrue(today.note().contains(TODAY.toString()));
        assertTrue(today.note().contains("测试行业"));

        // 昨天自己是就绪的
        assertTrue(readinessService.check(scope(YESTERDAY)).ready());
    }

    /** 别的数据集的成功批次不能让本任务就绪。 */
    @Test
    void otherDatasetBatchCannotUnblockThisJob() {
        batch("beauty-demo", "IMP-other", TODAY, TODAY);

        ReportModels.Readiness readiness = readinessService.check(scope(TODAY));
        assertFalse(readiness.ready());
        assertEquals("IMPORT_BATCH", readiness.blocking());
        // 别的数据集的批次不算数：本数据集下等于「一条已完成批次都没有」
        assertTrue(readiness.note().contains("没有已完成的导入批次"));
        assertTrue(readiness.note().contains("测试行业:user"));
    }

    /** 覆盖完整且当天确实零条：这是「确认零评论」，可以发布基础统计。 */
    @Test
    void zeroCommentsPublishOnlyWhenCoverageIsComplete() {
        batch("user", "IMP-today", TODAY, TODAY);

        ReportModels.Readiness readiness = readinessService.check(scope(TODAY));
        assertTrue(readiness.ready());
        assertTrue(readiness.zeroComments());
        assertEquals(0L, readiness.credential().dataCount());
        assertEquals("COVERED", readiness.credential().coveredWindows().get("current"));
        assertTrue(readiness.credential().processingFinished());
        assertNotNull(readiness.credential().dataVersion());
    }

    /** 数据补齐后同一任务自动恢复，不用重新提交。 */
    @Test
    void resumesAutomaticallyWhenBatchArrives() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, TODAY, null, false);
        jobService.runOne(submitted.getJobId());
        assertEquals(ReportModels.WAITING_DATA, jobService.progress(submitted.getJobId()).getStatus());
        assertEquals(0L, snapshotRepository.count());

        batch("user", "IMP-today", TODAY, TODAY);
        commentRepository.save(comment("t-1", TODAY, "IMP-today"));
        commentRepository.save(comment("t-2", TODAY, "IMP-today"));
        // 等待中的任务有 nextAttemptAt（扫描间隔）；测试里把它拨到过去，等价于「下一轮扫描到了」
        ReportJob job = jobRepository.findById(submitted.getJobId()).orElseThrow();
        job.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        jobRepository.save(job);

        jobService.runOne(submitted.getJobId());
        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        assertNotNull(progress.getSnapshotId());
        assertEquals(2L, readinessService.check(scope(TODAY)).credential().dataCount());
    }

    /** 相邻两天各自按自己的窗口计数：零评论不会串到隔壁。 */
    @Test
    void zeroCommentsBelongToTheirOwnDay() {
        batch("user", "IMP-range", YESTERDAY, TODAY);
        commentRepository.save(comment("y-1", YESTERDAY, "IMP-yesterday"));
        commentRepository.save(comment("y-2", YESTERDAY, "IMP-range"));

        ReportModels.Readiness yesterday = readinessService.check(scope(YESTERDAY));
        ReportModels.Readiness today = readinessService.check(scope(TODAY));

        assertTrue(yesterday.ready());
        assertFalse(yesterday.zeroComments());
        assertEquals(2L, yesterday.credential().dataCount());
        assertTrue(today.ready());
        assertTrue(today.zeroComments());
        assertEquals(0L, today.credential().dataCount());
        assertEquals(YESTERDAY, yesterday.credential().windowStart());
        assertEquals(TODAY, yesterday.credential().windowEndExclusive());
    }

    /** 官方通道的载体不在导入批次表，不能被误算为演示/用户数据而永久卡住源与索引对账。 */
    @Test
    void officialCarrierRowsDoNotInflateOtherDatasetExpectedCount() {
        batch("user", "IMP-current", TODAY, TODAY);
        commentRepository.save(comment("user-1", TODAY, "IMP-current"));
        Comment official = comment("off:http:c-official", TODAY, "OFFICIAL-2");
        official.setEngine("nlp-official");
        commentRepository.save(official);
        ReportModels.Readiness result = readinessService.check(scope(TODAY));
        assertTrue(result.ready());
        assertEquals(1L, result.credential().dataCount(), "官方载体不属于这个导入数据集");
    }

    /** 关系库的评论归属靠 batchNo：导入的评论必须带批次号，才会被算进对应数据集。 */
    private Comment comment(String id, LocalDate day, String batchNo) {
        Comment comment = new Comment();
        comment.setPlatformCommentId(id);
        comment.setContent("内容 " + id);
        comment.setSentiment(-1);
        comment.setSentimentLabel("差评");
        comment.setSku("测试商品");
        comment.setSource("test");
        comment.setBatchNo(batchNo);
        comment.setPublishTime(day.atTime(10, 0));
        return comment;
    }
}
