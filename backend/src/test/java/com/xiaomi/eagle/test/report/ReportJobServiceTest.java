package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.report.ReportJob;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.ReportSnapshot;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
import com.xiaomi.eagle.report.ReportSnapshotService;
import com.xiaomi.eagle.report.ReportVersion;
import com.xiaomi.eagle.report.ReportVersionRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 日报任务链路验收：唯一业务键、单执行者领取、等待数据、BASIC 发布与版本指针。
 *
 * <p>测试里没有配置模型（api-key 为空），所以每次都会走到「快照可信、解读不可用」的降级路径——
 * 这正好是文档要求的「重试耗尽后只发布正确的基础数据」。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportjob;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.analysis-attempts=1",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.min-sample=2",
        "eagle.report.max-wait-seconds=600",
        // 这个类要覆盖「模型不可用 → 重试耗尽仍发布基础版」，显式清空密钥，避免本机配置把用例变成 FULL
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
class ReportJobServiceTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 13);

    @Autowired
    ReportJobService jobService;
    @Autowired
    ReportJobRepository jobRepository;
    @Autowired
    ReportRunRepository runRepository;
    @Autowired
    ReportSnapshotRepository snapshotRepository;
    @Autowired
    ReportSnapshotService snapshotService;
    @Autowired
    ReportRecordRepository recordRepository;
    @Autowired
    ReportVersionRepository versionRepository;
    @Autowired
    ReportNotificationRepository notificationRepository;
    @Autowired
    CommentRepository commentRepository;
    @Autowired
    DatasetVersionRepository datasetVersionRepository;

    @BeforeEach
    void seed() {
        notificationRepository.deleteAll();
        versionRepository.deleteAll();
        recordRepository.deleteAll();
        snapshotRepository.deleteAll();
        runRepository.deleteAll();
        jobRepository.deleteAll();
        commentRepository.deleteAll();
        datasetVersionRepository.deleteAll();

        DatasetVersion dataset = new DatasetVersion();
        dataset.setIndustry("测试行业");
        dataset.setSimulated(Boolean.TRUE);
        dataset.setDatasetVersion("test-v1");
        dataset.setCompleted(Boolean.TRUE);
        dataset.setCommentCount(4L);
        dataset.setStartDate(BIZ_DATE);
        dataset.setEndDate(BIZ_DATE);
        dataset.setImportedAt(LocalDateTime.now());
        datasetVersionRepository.save(dataset);

        commentRepository.save(comment("c1", -1, "差评", "包装破损"));
        commentRepository.save(comment("c2", -1, "差评", "包装破损"));
        commentRepository.save(comment("c3", -1, "差评", "味道刺鼻"));
        commentRepository.save(comment("c4", 1, "好评", "很好用"));
    }

    @Test
    void submitsOncePerBusinessKey() {
        ReportModels.ProgressView first = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        ReportModels.ProgressView second = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);

        assertEquals(first.getJobId(), second.getJobId());
        assertEquals(1L, jobRepository.count());
    }

    @Test
    void publishesBasicVersionAndMovesPointerOnlyOnSuccess() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));

        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        assertEquals(ReportModels.MODE_BASIC, progress.getMode());
        assertEquals(1, progress.getVersionNo());
        assertNotNull(progress.getSnapshotId());
        assertEquals(1L, versionRepository.count());
        assertEquals(1L, snapshotRepository.count());
        assertEquals(1L, notificationRepository.count());

        Long recordId = recordRepository.findAll().get(0).getId();
        Long firstVersion = recordRepository.findAll().get(0).getCurrentVersionId();
        assertNotNull(firstVersion);

        // 重新生成：同一业务任务下开新一轮，成功才切指针
        jobService.submit(ReportModels.DAILY, BIZ_DATE, null, true);
        assertTrue(jobService.runOne(submitted.getJobId()));
        ReportModels.ProgressView second = jobService.progress(submitted.getJobId());
        assertEquals(2, second.getVersionNo());
        assertEquals(2L, versionRepository.count());
        assertEquals(2L, runRepository.count());

        Long latest = recordRepository.findById(recordId).orElseThrow().getCurrentVersionId();
        assertTrue(!latest.equals(firstVersion));
        assertEquals(latest, second.getVersionId());
        assertEquals(2, jobService.versions(recordId).size());
    }

    @Test
    void waitsWhenUpstreamDataIsNotReady() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY,
                BIZ_DATE.plusDays(7), null, false);
        jobService.runOne(submitted.getJobId());

        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.WAITING_DATA, progress.getStatus());
        assertEquals("SPARK_WATERMARK", progress.getErrorCode());
        assertEquals(0L, snapshotRepository.count());
        assertEquals(0L, versionRepository.count());
    }

    @Test
    void claimsOnlyOneExecutionUntilLeaseExpires() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        Long jobId = submitted.getJobId();
        LocalDateTime now = LocalDateTime.now();

        assertEquals(1, jobRepository.claim(jobId, "owner-a", now.plusMinutes(5), now));
        assertEquals(0, jobRepository.claim(jobId, "owner-b", now.plusMinutes(5), now));

        ReportJob job = jobRepository.findById(jobId).orElseThrow();
        assertEquals("owner-a", job.getLeaseOwner());

        // 租约过期（模拟进程重启）：可以被新的执行者领取
        job.setLeaseUntil(now.minusSeconds(1));
        jobRepository.save(job);
        assertEquals(1, jobRepository.claim(jobId, "owner-b", now.plusMinutes(5), now));
        assertEquals("owner-b", jobRepository.findById(jobId).orElseThrow().getLeaseOwner());
    }

    @Test
    void terminalWriteIsFencedByLeaseOwner() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        Long jobId = submitted.getJobId();
        LocalDateTime now = LocalDateTime.now();

        jobRepository.claim(jobId, "owner-a", now.plusMinutes(5), now);
        jobRepository.claim(jobId, "owner-a", now.plusMinutes(5), now); // 同一持有者可续租
        // 接管
        ReportJob job = jobRepository.findById(jobId).orElseThrow();
        job.setLeaseUntil(now.minusSeconds(1));
        jobRepository.save(job);
        jobRepository.claim(jobId, "owner-b", now.plusMinutes(5), now);

        // 旧执行者迟到的终态写入必须 0 行，不能覆盖新执行者
        int stale = jobRepository.finish(jobId, "owner-a", ReportModels.FAILED, "FAILED",
                "STALE", "迟到结果", null, null, now);
        assertEquals(0, stale);
        assertEquals("owner-b", jobRepository.findById(jobId).orElseThrow().getLeaseOwner());
    }

    @Test
    void keepsPublishedVersionWhenRefreshCannotStart() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        jobService.runOne(submitted.getJobId());
        Long recordId = recordRepository.findAll().get(0).getId();
        Long published = recordRepository.findById(recordId).orElseThrow().getCurrentVersionId();
        assertNotNull(published);

        // 数据被抽走：新一轮只能等待，发布指针必须停在原版本
        datasetVersionRepository.deleteAll();
        commentRepository.deleteAll();
        ReportModels.ProgressView again = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, true);
        jobService.runOne(again.getJobId());

        assertEquals(ReportModels.WAITING_DATA, jobService.progress(again.getJobId()).getStatus());
        assertEquals(published, recordRepository.findById(recordId).orElseThrow().getCurrentVersionId());
        assertEquals(1L, versionRepository.count());
        assertNotNull(jobService.versionDetail(published));
    }

    @Test
    void snapshotIsFrozenForTheSameRun() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        ReportJob job = jobRepository.findById(submitted.getJobId()).orElseThrow();
        ReportModels.Readiness readiness = ReportModels.Readiness.ready("v1", null, false,
                BIZ_DATE, BIZ_DATE);

        ReportSnapshot first = snapshotService.createOrGet(job, "run-frozen", Map.of("total", 4), readiness);
        // 源数据变了：同一执行仍然读原来那份快照
        ReportSnapshot second = snapshotService.createOrGet(job, "run-frozen", Map.of("total", 99), readiness);

        assertEquals(first.getSnapshotId(), second.getSnapshotId());
        assertEquals(4, snapshotService.read(second).get("total"));
        assertEquals(1L, snapshotRepository.count());
    }

    private Comment comment(String id, int sentiment, String label, String content) {
        Comment comment = new Comment();
        comment.setPlatformCommentId(id);
        comment.setContent(content);
        comment.setSentiment(sentiment);
        comment.setSentimentLabel(label);
        comment.setSku("演示护肤精华A");
        comment.setSource("test");
        comment.setPublishTime(BIZ_DATE.atTime(10, 0));
        return comment;
    }
}
