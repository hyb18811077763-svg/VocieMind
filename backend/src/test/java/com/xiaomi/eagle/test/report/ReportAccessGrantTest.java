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
 * 用户级 grant：授权单位是「数据集 + SKU 集合」，不是「数据集」。
 *
 * <p>配置（见 {@code @SpringBootTest}）：
 * <ul>
 *   <li>{@code alice} → {@code ds:测试行业:demo|sku:7002,9601}：仅两个单品；</li>
 *   <li>{@code dave} → {@code ds:测试行业:demo}：整个数据集（含全盘）；</li>
 *   <li>{@code bob} → {@code ds:美妆:official|sku:2001}：另一个数据集；</li>
 *   <li>{@code carol}：没有任何 grant 条目 → 回退到 {@code allowed-scope-keys=ds:测试行业:demo}。</li>
 * </ul>
 * 同一个数据集里换一个 SKU 就是越权，必须 403；grant 一旦存在就是权威判定，不再回退旧配置。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportgrant;DB_CLOSE_DELAY=-1",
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
        "eagle.report.access.users=alice,bob,carol,dave",
        "eagle.report.access.grants="
                + "alice=ds:测试行业:demo|sku:7002,9601;"
                + "dave=ds:测试行业:demo;"
                + "bob=ds:美妆:official|sku:2001",
        // 旧配置故意覆盖整个数据集：用来证明「有 grant 时 grant 说了算」，不会因为有它就被放行
        "eagle.report.access.allowed-scope-keys=ds:测试行业:demo",
        // alice 是维护者，但只授权了 7002：角色不能换来别的 SKU 的数据
        "eagle.report.access.maintainers=alice",
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportAccessGrantTest extends ReportAccessTestBase {

    private static final String SCOPE_7002 = DATASET_KEY + "|sku:7002";
    private static final String SCOPE_2001 = DATASET_KEY + "|sku:2001";

    /** 授权 SKU 可读：正文 200、预览 200 字节、下载 302 到短期预签名地址。 */
    @Test
    void grantedSkuCanReadBodyPreviewAndDownload() throws Exception {
        Long versionId = publish();
        markReady(versionId);
        retargetScope(versionId, SCOPE_7002);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value(versionId));

        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/pdf"));

        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header("X-User", "alice").param("disposition", "attachment"))
                .andExpect(status().isFound());
    }

    /** 同一数据集换 SKU = 越权：旧配置放行整个数据集也不能兜底，且给出具体原因。 */
    @Test
    void skuOutsideGrantIsForbiddenEvenWhenLegacyScopeCoversDataset() throws Exception {
        Long versionId = publish();
        markReady(versionId);
        retargetScope(versionId, SCOPE_2001);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "alice"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("SKU:2001")));
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", "alice"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", "alice"))
                .andExpect(status().isForbidden());
    }

    /** 全盘报告聚合了未授权的单品：只有整个数据集的授权才能读。 */
    @Test
    void wholeDatasetReportNeedsWholeDatasetGrant() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "alice"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("全盘")));
    }

    /** 数据集级授权覆盖全盘与所有单品。 */
    @Test
    void datasetLevelGrantCoversWholeDatasetAndEverySku() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "dave"))
                .andExpect(status().isOk());

        retargetScope(versionId, SCOPE_2001);
        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "dave"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", "dave"))
                .andExpect(status().isOk());
    }

    /** grant 指向别的数据集 → 403（不是「有授权就全放行」）。 */
    @Test
    void grantForAnotherDatasetIsForbidden() throws Exception {
        Long versionId = publish();
        Long recordId = recordIdOf(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "bob"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("ds:美妆:official")));
        mockMvc.perform(get("/api/ai/report-records/{id}", recordId).header("X-User", "bob"))
                .andExpect(status().isForbidden());
    }

    /** 没有 grant 条目的用户回退到旧配置（只比数据集，不分单品）。 */
    @Test
    void userWithoutGrantFallsBackToLegacyScopeKeys() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "carol"))
                .andExpect(status().isOk());

        retargetScope(versionId, SCOPE_2001);
        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", "carol"))
                .andExpect(status().isOk());
    }

    /** 列表按 grant 过滤：alice 只看到授权 SKU 的那条，管理员看到全部。 */
    @Test
    void listIsFilteredByGrant() throws Exception {
        Long versionId = publish();
        // 同一天的三个范围各一条记录：全盘 / 7002 / 2001
        mirrorRecord(versionId, SCOPE_7002, BIZ_DATE);
        mirrorRecord(versionId, SCOPE_2001, BIZ_DATE);

        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY").header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].scopeSku").value("7002"));

        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY").header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));

    }

    /** 按日期取单条时同样按 grant 判定：越权时不给正文，也不给「存在但没有内容」的暗示。 */
    @Test
    void datedLookupIsFilteredByGrant() throws Exception {
        Long versionId = publish();
        retargetScope(versionId, SCOPE_2001);

        mockMvc.perform(get("/api/ai/report-records")
                        .param("type", "DAILY").param("date", BIZ_DATE.toString())
                        .header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());

        mockMvc.perform(get("/api/ai/report-records")
                        .param("type", "DAILY").param("date", BIZ_DATE.toString())
                        .header("X-User", "dave"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value(versionId));
    }

    /** 地址里的 user / 预签名参数都不是身份：过期签名不能靠参数换来一份新地址。 */
    @Test
    void queryStringIdentityAndStaleSignatureNeverGrantAccess() throws Exception {
        Long versionId = publish();
        markReady(versionId);
        retargetScope(versionId, SCOPE_2001);

        // 匿名 + 过期签名参数 → 仍然 401，不会被当成「OSS 已放行」
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .param("x-oss-signature", "stub")
                        .param("x-oss-expires", "1")
                        .param("user", "alice"))
                .andExpect(status().isUnauthorized());

        // 有身份但越权 + 过期签名参数 → 403，且绝不 302 到新地址
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId)
                        .header("X-User", "alice")
                        .param("x-oss-signature", "stub")
                        .param("x-oss-expires", "1"))
                .andExpect(status().isForbidden());
    }

    /** 单品用户不能通过「先列表探测再按 recordId 打开」绕过：按记录读同样 403。 */
    @Test
    void recordReadRespectsSkuGrant() throws Exception {
        Long versionId = publish();
        retargetScope(versionId, SCOPE_2001);
        Long recordId = recordIdOf(versionId);

        mockMvc.perform(get("/api/ai/report-records/{id}", recordId).header("X-User", "alice"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records/{id}/versions", recordId).header("X-User", "alice"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-versions/{id}", versionId).header("X-User", "alice"))
                .andExpect(status().isForbidden());
    }

    /** 文件补偿：maintainer 名单里有 alice，但范围外同样 403（角色不等于全量数据）。 */
    @Test
    void maintainerOutsideScopeCannotRetryForeignFile() throws Exception {
        Long versionId = publish();
        retargetScope(versionId, SCOPE_2001);

        mockMvc.perform(post("/api/reports/versions/{id}/file/retry", versionId)
                        .header("X-User", "alice"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("SKU:2001")));
    }
}
