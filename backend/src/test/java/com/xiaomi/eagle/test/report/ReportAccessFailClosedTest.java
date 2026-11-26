package com.xiaomi.eagle.test.report;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 配置为空时一律 fail-closed：空白名单 = 谁都不认，空范围 = 谁都不给，空维护者 = 谁都不能补建。
 *
 * <p>这是旧实现的回归点：把空 {@code users} 当成 {@code *}，等于「请求里写个名字就能看任何报告」。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportfailclosed;DB_CLOSE_DELAY=-1",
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
        // 只放一个名字进白名单，其余授权配置全空
        "eagle.report.access.users=alice",
        "eagle.report.access.grants=",
        "eagle.report.access.allowed-scope-keys=",
        "eagle.report.access.maintainers=",
        "eagle.report.access.trust-gateway-header=false",
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportAccessFailClosedTest extends ReportAccessTestBase {

    /** 匿名 401；自报名字不在白名单 403；在白名单但没有任何范围 → 403 且说明是配置缺失。 */
    @Test
    void emptyScopeConfigurationDeniesEveryoneButAdmin() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "demo"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "alice"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("尚未配置可读报告范围")));

        // 列表同样拒绝，不会「先返回空列表再让人自己猜」
        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY").header("X-User", "alice"))
                .andExpect(status().isForbidden());

        // 唯一可读通道是显式配置的管理员口令（跨范围）
        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk());
    }

    /** 已撤销用户：名字从白名单里删掉之后，带旧名字一律 403。 */
    @Test
    void revokedUserIsForbidden() throws Exception {
        Long versionId = publish();
        Long recordId = recordIdOf(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "former-analyst"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records/{id}", recordId).header("X-User", "former-analyst"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", "former-analyst"))
                .andExpect(status().isForbidden());
    }

    /** 维护者名单为空 = 维护者通道关闭：连管理员口令都不能补建文件。 */
    @Test
    void emptyMaintainerListClosesRetryChannel() throws Exception {
        Long versionId = publish();

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-Admin-Token", "test-admin")
                        .header("X-Operator", "ops-zhang"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("维护者通道未启用")));
    }

    /** 管理员口令没配 = 通道关闭：演示内置口令在这个用例里必须失效。 */
    @Test
    void builtInDemoTokenIsRejectedWithoutExplicitConfig() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header("X-Admin-Token", "eagle-demo-admin"))
                .andExpect(status().isForbidden());
    }
}
