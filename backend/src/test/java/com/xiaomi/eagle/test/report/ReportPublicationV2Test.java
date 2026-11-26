package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.report.ReportBodyStore;
import com.xiaomi.eagle.report.ReportContentConflictException;
import com.xiaomi.eagle.report.ReportDigest;
import com.xiaomi.eagle.report.ReportJob;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportPublicationService;
import com.xiaomi.eagle.report.ReportPublicationV2Service;
import com.xiaomi.eagle.report.ReportRecord;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportRun;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.ReportSnapshot;
import com.xiaomi.eagle.report.ReportSnapshotDocRepository;
import com.xiaomi.eagle.report.ReportSnapshotDocStore;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 报告发布 V2 验收：两阶段发布、不可变快照、周期幂等、有限次等待、断点恢复。
 *
 * <p>这里没有配置模型密钥，所以走「快照可信、解读不可用 → BASIC」的降级路径，
 * 正好验证「只有 FULL/BASIC 可发布、没有可信快照就绝不发布」。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportpubv2;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.file.tick-ms=3600000",
        "eagle.report.analysis-attempts=1",
        "eagle.report.min-sample=2",
        "eagle.report.max-wait-seconds=600",
        // 有限次复查：两次就判失败，便于在一个用例里跑完
        "eagle.report.max-wait-checks=2",
        "eagle.report.check-interval-seconds=1",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
class ReportPublicationV2Test {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 15);

    @Autowired
    ReportJobService jobService;
    @Autowired
    ReportPublicationV2Service publicationV2;
    @Autowired
    ReportBodyStore bodyStore;
    @Autowired
    ReportSnapshotDocStore snapshotDocStore;
    @Autowired
    ReportSnapshotDocRepository snapshotDocRepository;
    @Autowired
    ReportJobRepository jobRepository;
    @Autowired
    ReportRunRepository runRepository;
    @Autowired
    ReportSnapshotRepository snapshotRepository;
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
    @Autowired
    com.fasterxml.jackson.databind.ObjectMapper objectMapper;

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
        snapshotDocRepository.deleteAll();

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
    void publishesWithDigestImmutableSnapshotAndSteps() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));

        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        assertEquals(ReportModels.MODE_BASIC, progress.getMode(), "没有可用模型时必须降级，不能假装 FULL");

        ReportVersion version = versionRepository.findById(progress.getVersionId()).orElseThrow();
        assertEquals("PUBLISHED", version.getStatus());
        assertNotNull(version.getContentDigest());

        String body = bodyStore.read(version);
        assertNotNull(body);
        assertEquals(ReportDigest.sha256(body), version.getContentDigest(), "内容摘要必须能核对正文");
        assertTrue(version.getSnapshotSteps().contains("BODY_WRITTEN"));
        assertTrue(version.getSnapshotSteps().contains("PUBLISH_PENDING"));
        assertTrue(version.getSnapshotSteps().contains("SNAPSHOT_FROZEN"));

        // 不可变快照：docId = reportVersionId，摘要与版本记录一致
        assertEquals(String.valueOf(version.getId()), version.getSnapshotRef());
        String snapshot = snapshotDocStore.read(String.valueOf(version.getId()));
        assertNotNull(snapshot, "快照文档必须真的写进去");
        assertEquals(ReportDigest.sha256(snapshot), version.getSnapshotSha256());
        assertEquals(1L, snapshotDocRepository.count());

        ReportRecord record = recordRepository.findAll().get(0);
        assertEquals(version.getId(), record.getCurrentVersionId());
        assertEquals(1, jobService.versions(record.getId()).size());
    }

    @Test
    void neverPublishesWhenScopeIsNotReady() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY,
                BIZ_DATE.plusDays(10), null, false);
        jobService.runOne(submitted.getJobId());

        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.WAITING_DATA, progress.getStatus());
        assertEquals(0L, versionRepository.count(), "范围未就绪时一条版本都不能有");
        assertEquals(0L, recordRepository.count());
        assertEquals(1, jobRepository.findById(submitted.getJobId()).orElseThrow().getWaitChecks(),
                "等待必须记复查次数，才能有限次后放弃");
    }

    @Test
    void givesUpAfterBoundedWaitChecks() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY,
                BIZ_DATE.plusDays(10), null, false);
        Long jobId = submitted.getJobId();

        jobService.runOne(jobId); // check 1 → WAITING_DATA
        assertEquals(ReportModels.WAITING_DATA, jobService.progress(jobId).getStatus());

        // 让下一次扫描立刻到期，再跑一次：超过 max-wait-checks=2 后判失败
        ReportJob job = jobRepository.findById(jobId).orElseThrow();
        job.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        jobRepository.save(job);
        jobService.runOne(jobId);
        assertEquals(ReportModels.WAITING_DATA, jobService.progress(jobId).getStatus());

        job = jobRepository.findById(jobId).orElseThrow();
        job.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        jobRepository.save(job);
        jobService.runOne(jobId);

        ReportModels.ProgressView exhausted = jobService.progress(jobId);
        assertEquals(ReportModels.FAILED, exhausted.getStatus());
        assertEquals("DATA_WAIT_EXHAUSTED", exhausted.getErrorCode());
        assertEquals(0L, versionRepository.count(), "等待耗尽也不能发布半成品");
    }

    @Test
    void resumesStagedVersionWithoutCreatingSecondVersion() {
        Long versionId = publish();

        // 模拟「正文已写、MySQL 事务没提交」：退回 PREPARING 并撤掉指针
        ReportVersion version = versionRepository.findById(versionId).orElseThrow();
        version.setStatus("PREPARING");
        versionRepository.save(version);
        ReportRecord record = recordRepository.findAll().get(0);
        Long recordId = record.getId();
        record.setCurrentVersionId(null);
        recordRepository.save(record);

        ReportJob job = jobRepository.findById(version.getJobId()).orElseThrow();
        LocalDateTime now = LocalDateTime.now();
        // 模拟「同一任务的执行者持有租约」：发布后租约已释放，这里直接挂上持有者
        job.setLeaseOwner("owner-resume");
        job.setLeaseUntil(now.plusMinutes(10));
        jobRepository.save(job);
        ReportRun run = runRepository.findByRunId(version.getRunId()).orElseThrow();

        Optional<ReportVersion> resumed = publicationV2.resumePrepared(job, "owner-resume", run);
        assertTrue(resumed.isPresent(), "暂存版本应能被识别并补提交");
        assertEquals(versionId, resumed.get().getId(), "必须沿用原版本，不能新建");
        assertEquals("PUBLISHED", resumed.get().getStatus());
        assertEquals(1L, versionRepository.count());
        assertEquals(1L, snapshotDocRepository.count());
        assertEquals(versionId, recordRepository.findById(recordId).orElseThrow().getCurrentVersionId(),
                "补提交后指针必须指回这一版");

        // 正文没有变化：恢复过程不重写、不重新生成
        assertEquals(version.getContentDigest(), ReportDigest.sha256(bodyStore.read(resumed.get())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsDifferentContentForTheSameStagedVersion() throws Exception {
        Long versionId = publish();
        ReportVersion version = versionRepository.findById(versionId).orElseThrow();
        Map<String, Object> originalBody = objectMapper.readValue(bodyStore.read(version), Map.class);
        version.setStatus("PREPARING");
        versionRepository.save(version);

        ReportJob job = jobRepository.findById(version.getJobId()).orElseThrow();
        job.setLeaseOwner("owner-stage");
        job.setLeaseUntil(LocalDateTime.now().plusMinutes(10));
        jobRepository.save(job);
        ReportRun run = runRepository.findByRunId(version.getRunId()).orElseThrow();
        ReportSnapshot snapshot = snapshotRepository.findByRunId(run.getRunId()).orElseThrow();
        ReportModels.ValidationResult validation = new ReportModels.ValidationResult(true,
                java.util.List.of(), Map.of("structure", true));

        Map<String, Object> otherBody = new LinkedHashMap<>();
        otherBody.put("report", Map.of("headline", "被换掉的结论"));
        otherBody.put("dataVersion", "ds-other");
        assertThrows(ReportContentConflictException.class, () -> publicationV2.stage(job, "owner-stage",
                        run, snapshot, ReportModels.MODE_FULL, otherBody, validation),
                "同一版本被写入不同内容必须冲突，不能悄悄覆盖");

        // 原内容重放是幂等的：不报错、不新增版本
        ReportVersion replayed = publicationV2.stage(job, "owner-stage", run, snapshot,
                ReportModels.MODE_BASIC, originalBody, validation);
        assertEquals(versionId, replayed.getId());
        assertEquals(version.getContentDigest(), replayed.getContentDigest());
        assertEquals(1L, versionRepository.count());
        assertEquals(ReportDigest.sha256(bodyStore.read(replayed)), version.getContentDigest());
    }

    @Test
    void staleVersionCannotRollBackPublishedPointer() {
        Long firstVersionId = publish();
        // 再发一版：版本 2 成为当前指针
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, true);
        assertTrue(jobService.runOne(submitted.getJobId()));
        ReportRecord record = recordRepository.findAll().get(0);
        Long current = record.getCurrentVersionId();
        assertNotNull(current);
        assertNotEquals(firstVersionId, current);

        // 老版本（v1）晚到的提交尝试：不能把指针退回去
        ReportVersion stale = versionRepository.findById(firstVersionId).orElseThrow();
        stale.setStatus("PREPARING");
        versionRepository.save(stale);

        ReportJob job = jobRepository.findById(stale.getJobId()).orElseThrow();
        job.setLeaseOwner("owner-late");
        job.setLeaseUntil(LocalDateTime.now().plusMinutes(10));
        jobRepository.save(job);
        ReportRun run = runRepository.findByRunId(stale.getRunId()).orElseThrow();

        assertThrows(ReportPublicationService.StaleExecutionException.class,
                () -> publicationV2.commitStaged(firstVersionId, "owner-late", run));
        assertEquals(current, recordRepository.findById(record.getId()).orElseThrow().getCurrentVersionId(),
                "指针必须停在更新的版本上");
    }

    private Long publish() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));
        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        return progress.getVersionId();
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
