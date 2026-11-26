package com.xiaomi.eagle.test.report;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 生产身份：只信网关注入的身份，并挡住「浏览器自带同名头」与「绕过网关直连后端」。
 *
 * <p>本用例打开 {@code trust-gateway-header=true} + {@code require-gateway-proxy=true}：
 * <ul>
 *   <li>{@code X-Authenticated-User} 是唯一身份来源，{@code X-User} 被完全忽略（网关剥离语义）；</li>
 *   <li>缺少 {@code X-Forwarded-*} 代理痕迹 = 直连入口，直接 403；</li>
 *   <li>身份来自网关不等于有数据权限：仍要命中 grant。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportgateway;DB_CLOSE_DELAY=-1",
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
        // 生产：没有自报身份白名单，身份只来自网关
        "eagle.report.access.users=",
        "eagle.report.access.grants=svc-report=ds:测试行业:demo",
        "eagle.report.access.allowed-scope-keys=",
        "eagle.report.access.maintainers=svc-ops",
        "eagle.report.access.trust-gateway-header=true",
        "eagle.report.access.require-gateway-proxy=true",
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportGatewayIdentityTest extends ReportAccessTestBase {

    private static final String PROXY = "X-Forwarded-For";
    private static final String GATEWAY = "X-Authenticated-User";

    /** 网关身份 + 代理痕迹 = 正常可读（正文 / 预览 / 下载）。 */
    @Test
    void gatewayIdentityBehindProxyCanRead() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header(GATEWAY, "svc-report").header(PROXY, "10.0.0.8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value(versionId));

        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId)
                        .header(GATEWAY, "svc-report").header(PROXY, "10.0.0.8"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/pdf"));

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header(GATEWAY, "svc-report").header(PROXY, "10.0.0.8"))
                .andExpect(status().isFound());

        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY")
                        .header(GATEWAY, "svc-report").header(PROXY, "10.0.0.8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    /** 直连入口（没有 X-Forwarded-*）即使自带网关头也 403：证明请求没经过网关。 */
    @Test
    void directConnectionWithoutProxyHeadersIsForbidden() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header(GATEWAY, "svc-report"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("直连")));
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header(GATEWAY, "svc-report"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header(GATEWAY, "svc-report"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY").header(GATEWAY, "svc-report"))
                .andExpect(status().isForbidden());
    }

    /** 浏览器伪造网关头 + 绕过网关 = 403；伪造头加代理痕迹也没有 grant，照样 403。 */
    @Test
    void forgedGatewayHeaderDoesNotImpersonateGrantedUser() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header(GATEWAY, "svc-report").header("X-User", "alice"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header(GATEWAY, "someone-else").header(PROXY, "10.0.0.8"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("无权")));
    }

    /** 可信网关模式下 X-User 被忽略：只带自报名字 = 没有身份（401）。 */
    @Test
    void selfReportedUserIsIgnoredWhenGatewayTrustIsOn() throws Exception {
        Long versionId = publish();

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header("X-User", "svc-report").header(PROXY, "10.0.0.8"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(containsString("X-Authenticated-User")));
    }

    /** 已撤销用户：网关仍认得出这个人，但 grant 已删 → 403（不是「登录了就放行」）。 */
    @Test
    void revokedUserWithoutGrantIsForbidden() throws Exception {
        Long versionId = publish();
        Long recordId = recordIdOf(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header(GATEWAY, "former-analyst").header(PROXY, "10.0.0.8"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records/{id}", recordId)
                        .header(GATEWAY, "former-analyst").header(PROXY, "10.0.0.8"))
                .andExpect(status().isForbidden());
    }

    /** 网关身份拿到的是数据集权限：记录一旦属于别的数据集，照样 403。 */
    @Test
    void gatewayIdentityIsStillBoundToItsDataset() throws Exception {
        Long versionId = publish();
        retargetScope(versionId, "ds:美妆:official");

        mockMvc.perform(get("/api/reports/versions/{id}", versionId)
                        .header(GATEWAY, "svc-report").header(PROXY, "10.0.0.8"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("ds:美妆:official")));
    }

    /** 维护者也要经网关认证：绕过代理直连 + 维护者名字同样 403。 */
    @Test
    void maintainerStillNeedsProxyEvidence() throws Exception {
        Long versionId = publish();

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header(GATEWAY, "svc-ops"))
                .andExpect(status().isForbidden());
    }
}
