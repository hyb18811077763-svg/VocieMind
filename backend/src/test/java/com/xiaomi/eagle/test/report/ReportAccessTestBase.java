package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.report.ReportFile;
import com.xiaomi.eagle.report.ReportFileRepository;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportRecord;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
import com.xiaomi.eagle.report.ReportVersion;
import com.xiaomi.eagle.report.ReportVersionRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 报告鉴权用例的公共夹具：造一份已发布版本 + 把 PDF 标成 READY（假 OSS，不连真桶）。
 *
 * <p>子类只负责声明自己的 {@code eagle.report.access.*} 配置，然后断言 401/403/200/302。
 * 数据集固定为「测试行业 + 模拟数据」，因此版本的范围键恒为 {@code ds:测试行业:demo}。
 */
abstract class ReportAccessTestBase {

    static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 16);
    /** 白名单里的合法用户。 */
    static final String USER = "alice";
    /** 该用例固定数据集键：对象级授权就按它比对。 */
    static final String DATASET_KEY = "ds:测试行业:demo";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ReportJobService jobService;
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

    /** 跑通一次日报发布，返回版本 ID；同时校验落库范围确实是预期数据集键。 */
    Long publish() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));
        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        var version = versionRepository.findById(progress.getVersionId()).orElseThrow();
        var record = recordRepository.findById(version.getRecordId()).orElseThrow();
        assertEquals(DATASET_KEY, record.getScopeKey(),
                "夹具假设版本范围是 " + DATASET_KEY + "，实际 " + record.getScopeKey());
        return progress.getVersionId();
    }

    /** 把 PDF 状态推到 READY，并往假 OSS 写一份字节。 */
    void markReady(Long versionId) {
        ReportFile file = fileRepository.findByVersion(versionId).orElseThrow();
        if (ReportFile.READY.equals(file.getState())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        if (!ReportFile.RUNNING.equals(file.getState())) {
            fileRepository.claim(file.getId(), "token-ready", now.plusMinutes(5), now);
        }
        String token = fileRepository.findById(file.getId()).orElseThrow().getExecutionToken();
        String key = "reports/" + versionId + "/PDF/attempt-1/" + "a".repeat(64) + ".pdf";
        storage.put(key, "%PDF-1.4 stub".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                "application/pdf");
        fileRepository.markReady(file.getId(), token, key, 14, "a".repeat(64), 1, now);
    }

    Long recordIdOf(Long versionId) {
        return versionRepository.findById(versionId).orElseThrow().getRecordId();
    }

    /**
     * 把已发布记录的范围键改成「数据集 + 单品」（鉴权只看范围键，报告正文内容与单品无关）。
     *
     * <p>为什么不直接按 SKU 提交任务：分析侧按 SKU 过滤后评论数为 0，任务会停在等待数据，
     * 拿不到已发布版本。这里只验证「授权判定」，所以直接把范围键改成单品形态。
     */
    void retargetScope(Long versionId, String scopeKey) {
        ReportRecord record = recordRepository.findById(recordIdOf(versionId)).orElseThrow();
        record.setScopeKey(scopeKey);
        recordRepository.save(record);
    }

    /** 同一版本再挂一条记录（同一天的全盘 / 单品各一条），用于验证列表按授权过滤。 */
    Long mirrorRecord(Long versionId, String scopeKey, LocalDate bizDate) {
        ReportVersion version = versionRepository.findById(versionId).orElseThrow();
        ReportRecord source = recordRepository.findById(version.getRecordId()).orElseThrow();
        ReportRecord record = new ReportRecord();
        record.setReportType(source.getReportType());
        record.setBizDate(bizDate);
        record.setScopeKey(scopeKey);
        record.setCurrentVersionId(versionId);
        record.setPublishedAt(LocalDateTime.now());
        return recordRepository.save(record).getId();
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
