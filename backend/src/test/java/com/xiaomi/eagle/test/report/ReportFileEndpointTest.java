package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.report.ReportFile;
import com.xiaomi.eagle.report.ReportFileRepository;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.ReportSnapshotRepository;
import com.xiaomi.eagle.report.ReportVersionRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报告中心接口验收：未 READY 不 500、越权 403、READY 才 302 到预签名 URL、未配置返回 NOT_CONFIGURED。
 *
 * <p>用假 OSS（内存对象 + 假签名），既不连真桶，也不改变鉴权语义：
 * {@code X-User} 白名单 + {@code X-Admin-Token} 与其它管理接口一致。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportfileapi;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.file.tick-ms=3600000",
        "eagle.report.analysis-attempts=1",
        "eagle.report.min-sample=2",
        "eagle.report.oss.enabled=true",
        "eagle.report.oss.bucket=voicemind-stub",
        "eagle.report.oss.region=cn-beijing",
        "eagle.report.oss.endpoint=https://voicemind-stub.oss-cn-beijing.aliyuncs.com",
        "eagle.report.oss.access-key-id=stub-ak",
        "eagle.report.oss.access-key-secret=stub-sk",
        "eagle.report.access.require-auth=true",
        "eagle.report.access.users=alice",
        // 对象级授权：这个用例的数据集是「测试行业 → ds:测试行业:demo」
        "eagle.report.access.allowed-scope-keys=ds:测试行业:demo",
        // 文件补偿是写操作：除身份外还要求维护者角色（见 ReportFileRetryMaintainerTest 的完整矩阵）
        "eagle.report.access.maintainers=ops-zhang",
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportFileEndpointTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 16);
    private static final String USER = "alice";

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

    @Test
    void requiresLoginAndRejectsUsersOutsideAllowlist() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}", versionId))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", USER))
                .andExpect(status().isAccepted());
    }

    @Test
    void notReadyReturnsStateInsteadOfServerError() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", USER))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(202))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("排队")));
    }

    @Test
    void readyFileRedirectsToShortLivedPresignedUrl() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        String location = mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header("X-User", USER)
                        .param("disposition", "inline"))
                .andExpect(status().isFound())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andReturn().getResponse().getHeader("Location");
        assertNotNull(location);
        assertTrue(location.contains("x-oss-signature=stub"), location);
        assertTrue(location.contains("x-oss-expires=300"), "预签名有效期必须写进签名：" + location);
        assertTrue(location.contains("inline"), location);

        String download = mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header("X-User", USER)
                        .param("disposition", "attachment"))
                .andExpect(status().isFound())
                .andReturn().getResponse().getHeader("Location");
        assertNotNull(download);
        assertTrue(download.contains("attachment"), "下载与预览的用途必须写死在签名里：" + download);
    }

    @Test
    void notConfiguredStorageIsReportedNotFatal() throws Exception {
        Long versionId = publish();
        storage.enabled.set(false);

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$.data.ready").value(false));

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.file.state").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$.data.report.report.headline").exists());
    }

    @Test
    void unpublishedVersionCannotExposeFile() throws Exception {
        Long versionId = publish();
        var version = versionRepository.findById(versionId).orElseThrow();
        version.setStatus("PREPARING");
        versionRepository.save(version);

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", USER))
                .andExpect(status().isConflict());
    }

    @Test
    void retryRequiresAdminAndRespectsReadyTerminal() throws Exception {
        Long versionId = publish();
        ReportFile file = fileRepository.findByVersion(versionId).orElseThrow();

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "wrong"))
                .andExpect(status().isForbidden());

        // 失败后可补偿：回到 PENDING，并留下操作者与原因
        LocalDateTime now = LocalDateTime.now();
        fileRepository.claim(file.getId(), "token-x", now.plusMinutes(5), now);
        fileRepository.markFailed(file.getId(), "token-x", "RENDER_FAILED", "字体缺失", now);

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "test-admin")
                        .header("X-Operator", "ops-zhang")
                        .contentType("application/json")
                        .content("{\"reason\":\"补齐中文字体后重建\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("PENDING"))
                .andExpect(jsonPath("$.data.attempts").value(0));

        ReportFile requeued = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals("ops-zhang", requeued.getOperator());
        assertEquals("补齐中文字体后重建", requeued.getReason());

        // READY 之后不允许重建：同一版本不覆盖旧文件
        markReady(versionId);
        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "test-admin")
                        .header("X-Operator", "ops-zhang"))
                .andExpect(status().isConflict());
    }

    @Test
    void versionDetailCarriesBodyAndFileState() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value(versionId))
                .andExpect(jsonPath("$.data.mode").value(ReportModels.MODE_BASIC))
                .andExpect(jsonPath("$.data.report").exists())
                .andExpect(jsonPath("$.data.file.state").value("PENDING"))
                .andExpect(jsonPath("$.data.file.configured").value(true))
                .andExpect(jsonPath("$.data.file.ready").value(false));
    }

    private Long publish() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false);
        assertTrue(jobService.runOne(submitted.getJobId()));
        ReportModels.ProgressView progress = jobService.progress(submitted.getJobId());
        assertEquals(ReportModels.PUBLISHED, progress.getStatus());
        return progress.getVersionId();
    }

    private void markReady(Long versionId) {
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