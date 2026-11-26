package com.xiaomi.eagle.test.ai;

import com.alibaba.nacos.api.config.ConfigService;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 默认关闭 Nacos 时的启动契约：不创建 ConfigService、不连远端、
 * 提示词与运行参数全部来自本地默认，应用照常可用。
 */
@SpringBootTest
class ConfigDisabledBootstrapTest {

    @Autowired
    private AiConfigManager configManager;

    @Autowired
    private ApplicationContext context;

    @Test
    void noNacosClientBeanAndLocalSnapshot() {
        assertTrue(context.getBeansOfType(ConfigService.class).isEmpty(),
                "eagle.nacos.enabled=false 时不得创建 Nacos 客户端");
        assertEquals(Boolean.FALSE, configManager.status().get("enabled"));
        AiConfigSnapshot snapshot = configManager.current();
        assertEquals(AiConfigSnapshot.SOURCE_LOCAL, snapshot.promptsSource());
        assertEquals(AiConfigSnapshot.SOURCE_LOCAL, snapshot.runtimeSource());
        assertEquals("local-v1", snapshot.promptDeclaredVersion());
        assertEquals("UNKNOWN", configManager.status().get("connectionStatus"),
                "未启用时连接状态只能是 UNKNOWN，不能虚报 UP");
    }
}
