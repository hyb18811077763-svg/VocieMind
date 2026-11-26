package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;

import java.time.LocalDateTime;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 文件补偿（POST /file/retry）的写权限：不是管理员口令就够，必须是维护者角色，并留审计。
 *
 * <p>维护者 = {@code eagle.report.access.maintainers} 里的人。审计记录操作者 / 目标版本 / 理由 / 时间，
 * 且理由里的口令与签名 URL 必须脱敏 —— 日志一旦落到共享采集，等于把文件对外公开。
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportretry;DB_CLOSE_DELAY=-1",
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
        "eagle.report.access.users=alice,ops-zhang",
        "eagle.report.access.allowed-scope-keys=ds:测试行业:demo",
        // 维护者只有 ops-zhang：alice 能读这份报告，但不是维护者
        "eagle.report.access.maintainers=ops-zhang",
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportFileRetryMaintainerTest extends ReportAccessTestBase {

    /** 能读 ≠ 能补建：普通用户 403，维护者 200 且落操作者与原因。 */
    @Test
    void retryRequiresMaintainerRole() throws Exception {
        Long versionId = publish();
        failFile(versionId);

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-User", "alice")
                        .contentType("application/json")
                        .content("{\"reason\":\"补建\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("不是报告维护者")));

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-User", "ops-zhang")
                        .contentType("application/json")
                        .content("{\"reason\":\"补齐中文字体后重建\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("PENDING"));

        ReportFile requeued = fileRepository.findByVersion(versionId).orElseThrow();
        assertEquals("ops-zhang", requeued.getOperator());
        assertEquals("补齐中文字体后重建", requeued.getReason());
    }

    /** 管理员口令同样要报出维护者身份：没填 X-Operator（或填了非维护者）= 403。 */
    @Test
    void adminTokenStillNeedsMaintainerIdentity() throws Exception {
        Long versionId = publish();
        failFile(versionId);

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "test-admin")
                        .header("X-Operator", "alice"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "test-admin"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "test-admin")
                        .header("X-Operator", "ops-zhang")
                        .contentType("application/json")
                        .content("{\"reason\":\"工单 #482 补偿\"}"))
                .andExpect(status().isOk());
    }

    /** 审计四要素齐全，且理由里的口令 / 签名 URL 被脱敏（日志里不得出现）。 */
    @Test
    void retryAuditLogsWhoWhatWhyWhenWithoutSecrets(CapturedOutput output) throws Exception {
        Long versionId = publish();
        failFile(versionId);

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-User", "ops-zhang")
                        .contentType("application/json")
                        .content("{\"reason\":\"补建 token=SECRET-abc "
                                + "https://voicemind-stub.oss-cn-beijing.aliyuncs.com/x.pdf?x-oss-signature=deadbeef\"}"))
                .andExpect(status().isOk());

        // 只看审计/补偿那几行：上下文启动日志与本断言无关
        String log = output.getOut();
        String audited = log.lines()
                .filter(line -> line.contains("event=file-retry") || line.contains("report file requeued"))
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(audited.contains("event=file-retry"), "审计缺少事件名：" + log);
        assertTrue(audited.contains("operator=ops-zhang"), "审计缺少操作者：" + log);
        assertTrue(audited.contains("version=" + versionId), "审计缺少目标版本：" + log);
        assertTrue(audited.contains("at="), "审计缺少时间：" + log);
        assertTrue(audited.contains("token=<redacted>"), "口令未脱敏：" + audited);
        assertFalse(audited.contains("SECRET-abc"), "日志泄露了口令：" + audited);
        assertFalse(audited.contains("deadbeef"), "日志泄露了签名：" + audited);
        assertFalse(audited.contains("test-admin"), "日志泄露了管理员口令：" + audited);
    }

    /** 维护者也只是「身份 + 角色」，范围之外的文件依然 403。 */
    @Test
    void maintainerCannotRetryOutsideItsScope() throws Exception {
        Long versionId = publish();
        failFile(versionId);
        retargetScope(versionId, "ds:美妆:official");

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-User", "ops-zhang"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("ds:美妆:official")));
    }

    private void failFile(Long versionId) {
        ReportFile file = fileRepository.findByVersion(versionId).orElseThrow();
        LocalDateTime now = LocalDateTime.now();
        fileRepository.claim(file.getId(), "token-fail", now.plusMinutes(5), now);
        fileRepository.markFailed(file.getId(), "token-fail", "RENDER_FAILED", "字体缺失", now);
    }
}
