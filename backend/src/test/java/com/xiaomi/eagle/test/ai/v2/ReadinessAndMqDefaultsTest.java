package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.service.BusinessReadinessService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 联调修复验收：存活/业务就绪分开，采集与正式投影默认统一 RabbitMQ。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:readiness_mq;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false",
        "voicemind.ai.redis.enabled=false"
})
@AutoConfigureMockMvc
class ReadinessAndMqDefaultsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BusinessReadinessService readiness;

    @Autowired
    private Environment environment;

    @Test
    void healthAndBusinessReadinessAreSeparate() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/api/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alive").value(true))
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.empty").value(true))
                .andExpect(jsonPath("$.demoMode").value(false));
        assertTrue(readiness.isReady());
        assertNotEquals(null, readiness.getDatasetVersion());
    }

    @Test
    void readinessStateTransitionsAreObservable() {
        // 用独立实例验证状态机，避免污染共享 Spring 上下文中的业务就绪状态。
        BusinessReadinessService local = new BusinessReadinessService(
                org.mockito.Mockito.mock(com.xiaomi.eagle.repository.DatasetVersionRepository.class),
                org.mockito.Mockito.mock(com.xiaomi.eagle.repository.CommentRepository.class));
        local.markImporting("导入中");
        assertEquals(BusinessReadinessService.State.IMPORTING, local.getState());
        assertFalse(local.isReady());

        local.markReady("demo-v1", 5400);
        assertTrue(local.isReady());
        assertEquals("demo-v1", local.getDatasetVersion());
        assertEquals(5400, local.getCommentCount());
        assertFalse(local.isEmpty());

        local.markFailed("数据包校验失败");
        assertEquals(BusinessReadinessService.State.FAILED, local.getState());
        assertFalse(local.isReady());
    }

    @Test
    void collectedAndOfficialTransportsDefaultToRabbitMq() {
        assertEquals("rabbitmq", environment.getProperty("eagle.mq.collect.transport"));
        assertEquals("rabbitmq", environment.getProperty("eagle.mq.official.transport"));
    }
}
