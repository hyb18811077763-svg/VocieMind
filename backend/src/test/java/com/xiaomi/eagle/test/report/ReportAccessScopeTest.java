package com.xiaomi.eagle.test.report;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 对象级授权：身份合法 ≠ 能看这一份。
 *
 * <p>同一套后端换一份访问范围配置（只授权 {@code ds:美妆:official}），而库里那份报告属于
 * {@code ds:测试行业:demo}：白名单用户 alice 依然必须 403，列表也不许把这份报告返回给她。
 * 管理员口令是唯一允许跨范围的角色。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportaccessscope;DB_CLOSE_DELAY=-1",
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
        // 故意授权到另一个数据集：版本属于 ds:测试行业:demo，不在这个范围里
        "eagle.report.access.allowed-scope-keys=ds:美妆:official",
        "eagle.demo.enabled=false",
        "eagle.demo.admin-token=test-admin",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
@Import(ReportFakeOss.Config.class)
class ReportAccessScopeTest extends ReportAccessTestBase {

    @Test
    void userOutsideScopeIsForbiddenEvenWithValidIdentity() throws Exception {
        Long versionId = publish();
        Long recordId = recordIdOf(versionId);
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-User", USER))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/file", versionId).header("X-User", USER))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId).header("X-User", USER))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records/{id}", recordId).header("X-User", USER))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ai/report-records/{id}/versions", recordId).header("X-User", USER))
                .andExpect(status().isForbidden());
    }

    /** 列表按范围过滤，不是整表下发：越权用户看到空列表，管理员看到那一条。 */
    @Test
    void listIsFilteredByScope() throws Exception {
        publish();

        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY").header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        // 带日期的查询同样按范围过滤：没有可读记录就返回 null，而不是别人的正文
        mockMvc.perform(get("/api/ai/report-records")
                        .param("type", "DAILY")
                        .param("date", BIZ_DATE.toString())
                        .header("X-User", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());

        mockMvc.perform(get("/api/ai/report-records").param("type", "DAILY")
                        .header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void adminTokenStillCrossesScope() throws Exception {
        Long versionId = publish();
        markReady(versionId);

        mockMvc.perform(get("/api/reports/versions/{id}", versionId).header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value(versionId));
        mockMvc.perform(get("/api/reports/versions/{id}/pdf", versionId)
                        .header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk());
    }
}
