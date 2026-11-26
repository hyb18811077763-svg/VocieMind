package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.report.RdbReportBodyStore;
import com.xiaomi.eagle.report.ReportBodyStore;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
import com.xiaomi.eagle.report.ReportVersion;
import com.xiaomi.eagle.report.ReportVersionRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ③ 正文存储适配：写入失败时旧版本必须还能读，指针不动。
 *
 * <p>这里把正文存储换成一个可开关的失败桩，模拟 MongoDB 不可用；
 * 真实实现（{@code MongoReportBodyStore}）在写后读回校验失败时同样抛异常。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportbody;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.analysis-attempts=1",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.min-sample=2",
        "eagle.report.publish-attempts=1"})
class ReportBodyStoreFailureTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 14);

    @TestConfiguration
    static class FailingStoreConfig {
        @Bean
        @Primary
        ToggleableStore toggleableStore(RdbReportBodyStore delegate) {
            return new ToggleableStore(delegate);
        }
    }

    static class ToggleableStore implements ReportBodyStore {
        static volatile boolean failing;
        private final ReportBodyStore delegate;

        ToggleableStore(ReportBodyStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(ReportVersion version, String body) {
            if (failing) {
                throw new IllegalStateException("模拟 MongoDB 写入失败");
            }
            delegate.write(version, body);
        }

        @Override
        public String read(ReportVersion version) {
            return delegate.read(version);
        }

        @Override
        public String kind() {
            return delegate.kind();
        }
    }

    @Autowired
    ReportJobService jobService;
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

    @BeforeEach
    void seed() {
        ToggleableStore.failing = false;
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
        dataset.setDatasetVersion("test-body");
        dataset.setCompleted(Boolean.TRUE);
        dataset.setCommentCount(3L);
        dataset.setStartDate(BIZ_DATE);
        dataset.setEndDate(BIZ_DATE);
        dataset.setImportedAt(LocalDateTime.now());
        datasetVersionRepository.save(dataset);

        commentRepository.save(comment("b1", -1, "差评", "包装破损"));
        commentRepository.save(comment("b2", -1, "差评", "味道刺鼻"));
        commentRepository.save(comment("b3", 1, "好评", "很好用"));
    }

    @AfterEach
    void reset() {
        ToggleableStore.failing = false;
    }

    @Test
    void keepsPreviousVersionReadableWhenBodyWriteFails() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));

        Long recordId = recordRepository.findAll().get(0).getId();
        Long published = recordRepository.findById(recordId).orElseThrow().getCurrentVersionId();
        assertNotNull(published);
        ReportModels.VersionDetail before = jobService.versionDetail(published);
        assertTrue(before.getReport().containsKey("report"));

        ToggleableStore.failing = true;
        jobService.submit(ReportModels.DAILY, BIZ_DATE, null, true);
        jobService.runOne(submitted.getJobId());

        Long stillPublished = recordRepository.findById(recordId).orElseThrow().getCurrentVersionId();
        assertEquals(published, stillPublished, "正文写失败不得切发布指针");
        assertEquals(1L, versionRepository.count(), "失败的那一版不应留下半成品");
        ReportModels.VersionDetail after = jobService.versionDetail(published);
        assertEquals(before.getVersionNo(), after.getVersionNo());
        assertEquals(before.getMode(), after.getMode());
        assertEquals(before.getReport(), after.getReport(), "旧版必须继续可读");

        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        // 发布失败按可重试处理：任务留在 PENDING 等下一拍，错误码要能看出是正文写失败
        assertTrue(ReportModels.FAILED.equals(progress.getStatus())
                || ReportModels.PENDING.equals(progress.getStatus()), progress.getStatus());
        assertNotNull(progress.getErrorCode());
    }

    private Comment comment(String key, int sentiment, String label, String content) {
        Comment comment = new Comment();
        comment.setPlatformCommentId(key);
        comment.setContent(content);
        comment.setSentiment(sentiment);
        comment.setSentimentLabel(label);
        comment.setSku("演示护肤精华A");
        comment.setSource("test");
        comment.setPublishTime(BIZ_DATE.atTime(12, 0));
        return comment;
    }
}
