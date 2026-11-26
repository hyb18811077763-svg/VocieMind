package com.xiaomi.eagle.test.report;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报告身份边界：地址里写个名字不算身份。
 *
 * <p>审查方实测的洞就在这里 —— {@code GET /api/reports/versions/5/pdf?user=任意名字} 曾返回 200。
 * 现在身份只认请求头：管理员口令（且必须是显式配置的非默认值）→ 网关头 → 白名单内的 X-User；
 * 参数里的 {@code user} 一律忽略。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportaccessid;DB_CLOSE_DELAY=-1",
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
        // 默认配置的对照：身份白名单只放 alice，范围只放这份报告的数据集
        "eagle.report.access.require-auth=true",
        "eagle.report.access.users=alice",
        "eagle.report.access.allowed-scope-keys=ds:测试行业:demo",
        // 演示口令在这个用例里必须失效：demo 关闭，管理员口令是显式配置的 test-admin
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportAccessControlTest extends ReportAccessTestBase {

    @Test
    void anonymousReadsAreRejectedEverywhere() throws Exception {
        Long versionId = publish();
        Long recordId = recordIdOf(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId))
                .andExpect(status().isUnauthorized());
        // 旧入口同样是正文，不能因为换了路径就匿名可读
        mockMvc.perform(get("/api/ai/report-records"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/ai/report-records/{id}", recordId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/ai/report-records/{id}/versions", recordId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/ai/report-versions/{id}", versionId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId))
                .andExpect(status().isUnauthorized());
    }

    /** 伪造 {@code ?user=} 不再有任何作用：参数被忽略，仍按「没身份」拒绝。 */
    @Test
    void queryUserParameterNoLongerGrantsAccess() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).param("user", "alice"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).param("user", "test-admin"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/reports/versions/{id}", versionId).param("user", "alice"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .param("disposition", "inline").param("user", "alice"))
                .andExpect(status().isUnauthorized());
        // 非白名单的名字更不可能靠参数混进来
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).param("user", "bob"))
                .andExpect(status().isUnauthorized());
    }

    /** 自报 X-User 不在白名单（空名单也一样）= 403，不是「有名字就放行」。 */
    @Test
    void selfReportedUserOutsideAllowlistIsForbidden() throws Exception {
        Long versionId = publish();
        Long recordId = recordIdOf(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records/{id}", recordId).header("X-User", "bob"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-versions/{id}", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden());
    }

    /** 白名单内且范围匹配 → 正文 200、下载 302、预览 200 字节。 */
    @Test
    void allowlistedUserWithMatchingScopeCanRead() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value(versionId));

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header("X-User", USER).param("disposition", "inline"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", containsString("x-oss-signature=stub")));

        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/pdf"));
    }

    /** 显式配置的非默认管理员口令 → 跨范围可读（运维排查 / 客服代查）。 */
    @Test
    void configuredAdminTokenReadsAcrossScopes() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/pdf"));
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header("X-Admin-Token", "test-admin").param("disposition", "attachment"))
                .andExpect(status().isFound());
    }

    /** 演示口令只在 demo 模式生效：demo.enabled=false 时 eagle-demo-admin 一律拒绝。 */
    @Test
    void builtInDemoTokenIsRejectedWhenDemoIsOff() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-Admin-Token", "eagle-demo-admin"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId)
                        .header("X-Admin-Token", "eagle-demo-admin"))
                .andExpect(status().isForbidden());
    }

    /** 不认识的版本返回 403（不是 404）：状态码不能用来探出别人的报告是否存在。 */
    @Test
    void unknownVersionIsForbiddenNotNotFound() throws Exception {
        publish();
        long missing = 987654L;

        mockMvc.perform(get("/api/reports/versions/{id}", missing).header("X-User", USER))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", missing).header("X-User", USER))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-versions/{id}", missing).header("X-User", USER))
                .andExpect(status().isForbidden());
    }
}
