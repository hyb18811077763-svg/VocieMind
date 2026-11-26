package com.xiaomi.eagle.test.official;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 就绪接口的"线上形态"：路由真的注册了、鉴权真的先于查数据。
 *
 * <p>为什么单测之外还要一条 HTTP 级用例：Spring 里同一 base path 挂两个控制器
 * （{@code OfficialSyncAdminController} + {@code OfficialReadinessController}）如果路径写重了，
 * 是启动期/请求期才炸的，纯单测永远发现不了；而无令牌时 401 必须发生在碰 Mongo/ES 之前，
 * 否则未配置存储的环境会先抛 500，运维会误判成"服务坏了"而不是"没带令牌"。
 */
@SpringBootTest(properties = {
        "eagle.demo.admin-token=tok-123",
        "eagle.demo.write-enabled=true"
})
@AutoConfigureMockMvc
class OfficialReadinessEndpointTest {

    @Autowired
    private MockMvc mvc;

    @Test
    @DisplayName("GET /api/admin/official/sync/readiness：未带令牌 401，令牌错误 403（都在查数据之前）")
    void readinessEndpointIsGuarded() throws Exception {
        mvc.perform(get("/api/admin/official/sync/readiness"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        mvc.perform(get("/api/admin/official/sync/readiness").header("X-Admin-Token", "nope"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }
}
