package com.xiaomi.eagle.test.official;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * open-api 的线上行为：通道打开但没配 key 时，任何请求都在入口被拒。
 *
 * <p>这条用例的价值在于顺序：鉴权必须发生在"碰 Mongo"之前。
 * 如果先建索引再校验 key，未配置 key 的环境会先抛存储异常（503），
 * 运维会去查数据库，而不是发现"根本没人配 key"。
 */
@SpringBootTest(properties = {
        "eagle.nlp.official.enabled=true",
        "eagle.nlp.official.api-keys="
})
@AutoConfigureMockMvc
class OfficialOpenApiTest {

    private static final String BODY = """
            {"ingestBatchId":"B-20261125-0001","source":"jd","govVersion":10,"resultVersion":1,
             "results":[{"sourceCommentId":"100234","content":"主板发热严重","sku":"7002",
                         "publishTime":"2026-11-25 10:12:00","score":2,"sentimentLabel":"差评","sentiment":-1}]}
            """;

    @Autowired
    private MockMvc mvc;

    @Test
    @DisplayName("api-keys 为空：带 key、不带 key、GET 查询一律 403")
    void emptyApiKeysRejectsEveryRequest() throws Exception {
        mvc.perform(post("/api/open/v1/nlp/results")
                        .header("X-Api-Key", "any-key")
                        .header("X-Api-Timestamp", "1795313520")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        mvc.perform(post("/api/open/v1/nlp/results")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/open/v1/nlp/batches/B-20261125-0001").header("X-Api-Key", "any-key"))
                .andExpect(status().isForbidden());
    }
}
