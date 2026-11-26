package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.report.ReportDigest;
import com.xiaomi.eagle.report.ReportFile;
import com.xiaomi.eagle.report.ReportFileRepository;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportPdfFileWorker;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
import com.xiaomi.eagle.report.ReportVersion;
import com.xiaomi.eagle.report.ReportVersionRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「上传成功但状态没提交」的断点验收：假 OSS + 假提交钩子，重跑只能补 READY，不能重渲染/重传。
 *
 * <p>这是整条 PDF 链路最危险的一步：OSS 已经写了对象，MySQL 事务回滚。如果重跑时不核验
 * 候选对象，就会生成第二个对象、同一版本两份内容；如果直接把状态标 READY 而对象其实不存在，
 * 前端拿到的就是 404 的签名链接。这里两头都断言。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportossstub;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.file.tick-ms=3600000",
        "eagle.report.analysis-attempts=1",
        "eagle.report.min-sample=2",
        "eagle.report.max-wait-seconds=600",
        "eagle.report.oss.enabled=true",
        "eagle.report.oss.bucket=voicemind-stub",
        "eagle.report.oss.region=cn-beijing",
        "eagle.report.oss.endpoint=https://voicemind-stub.oss-cn-beijing.aliyuncs.com",
        "eagle.report.oss.access-key-id=stub-ak",
        "eagle.report.oss.access-key-secret=stub-sk",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@Import(ReportFakeOss.Config.class)
class ReportFileOssStubTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 14);

    @Autowired
    ReportJobService jobService;
    @Autowired
    ReportPdfFileWorker worker;
    @Autowired
    ReportFileRepository fileRepository;
    @Autowired
    ReportVersionRepository versionRepository;
    @Autowired
    ReportRecordRepository recordRepository;
    @Autowired
    ReportJobRepository jobRepository;
    @Autowired
    ReportRunRepository runRepository;
    @Autowired
    ReportSnapshotRepository snapshotRepository;
    @Autowired
    ReportNotificationRepository notificationRepository;
    @Autowired
    CommentRepository commentRepository;
    @Autowired
    DatasetVersionRepository datasetVersionRepository;
    @Autowired
    ReportFakeOss.FakeStorage storage;
    @Autowired
    ReportFakeOss.FakeCommitHook hook;

    @BeforeEach
    void seed() {
        notificationRepository.deleteAll();
        fileRepository.deleteAll();
        versionRepository.deleteAll();
        recordRepository.deleteAll();
        snapshotRepository.deleteAll();
        runRepository.deleteAll();
        jobRepository.deleteAll();
        commentRepository.deleteAll();
        datasetVersionRepository.deleteAll();
        storage.objects.clear();
        storage.puts.set(0);
        storage.enabled.set(true);
        hook.failNext.set(false);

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
    void reuploadIsSkippedWhenObjectAlreadyExistsButStateWasNotCommitted() {
        Long versionId = publishAndGetVersionId();

        ReportFile file = fileRepository.findByVersion(versionId).orElseThrow();
        assertEquals(ReportFile.PENDING, file.getState(), "发布事务必须种下 PENDING 文件任务");
        assertEquals(ReportFile.PDF, file.getFileType());

        // 第一次：渲染 + 上传成功，但最终状态提交失败（模拟 MySQL 事务回滚）
        hook.failNext.set(true);
        assertTrue(worker.process(file.getId()));

        ReportFile interrupted = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.RETRY_WAIT, interrupted.getState());
        assertEquals(1, storage.puts.get(), "对象应该已经上传成功");
        assertNotNull(interrupted.getCandidateObjectKey(), "候选对象键必须落库，供下次核验");
        assertNotNull(interrupted.getSha256());
        assertTrue(storage.exists(interrupted.getCandidateObjectKey()));
        assertNull(interrupted.getObjectKey(), "状态没提交，不能有已确认对象键");

        // 第二次：对象已在，只补 READY
        interrupted.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        fileRepository.save(interrupted);
        assertTrue(worker.process(file.getId()));

        ReportFile ready = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.READY, ready.getState());
        assertEquals(1, storage.puts.get(), "重跑不得再次上传（更不能重渲染出第二份内容）");
        assertNotNull(ready.getObjectKey());
        assertEquals(ready.getCandidateObjectKey(), ready.getObjectKey());
        assertTrue(ready.getPageCount() != null && ready.getPageCount() >= 1);
        assertEquals(ReportDigest.sha256(storage.objects.get(ready.getObjectKey())), ready.getSha256(),
                "库里摘要必须等于对象实际内容的摘要");
        assertEquals(hook.calls.get(), 2, "两次执行各自只尝试一次提交");

        // 对象键格式：reports/{versionId}/PDF/attempt-{n}/{sha256}.pdf
        assertTrue(ready.getObjectKey().startsWith("reports/" + versionId + "/PDF/attempt-"),
                ready.getObjectKey());
        assertTrue(ready.getObjectKey().endsWith(ready.getSha256() + ".pdf"), ready.getObjectKey());
    }

    @Test
    void unpublishedVersionNeverProducesAFile() {
        Long versionId = publishAndGetVersionId();
        ReportFile file = fileRepository.findByVersion(versionId).orElseThrow();

        // 人为把版本退回暂存态：文件任务不得为未发布版本生成 PDF
        ReportVersion version = versionRepository.findById(versionId).orElseThrow();
        version.setStatus("PREPARING");
        versionRepository.save(version);

        assertTrue(worker.process(file.getId()));
        ReportFile failed = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.FAILED, failed.getState());
        assertEquals("VERSION_NOT_PUBLISHED", failed.getErrorCode());
        assertEquals(0, storage.puts.get());
    }

    @Test
    void claimIsFencedSoTwoWorkersDoNotRenderTwice() {
        Long versionId = publishAndGetVersionId();
        ReportFile file = fileRepository.findByVersion(versionId).orElseThrow();
        LocalDateTime now = LocalDateTime.now();

        // 另一个执行者先拿走租约
        assertEquals(1, fileRepository.claim(file.getId(), "other-worker", now.plusMinutes(5), now));
        assertTrue(!worker.process(file.getId()), "抢不到租约就不该执行");
        assertEquals(0, storage.puts.get());
    }

    private Long publishAndGetVersionId() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));
        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        assertNotNull(progress.getVersionId());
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
