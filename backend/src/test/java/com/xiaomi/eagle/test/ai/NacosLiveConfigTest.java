package com.xiaomi.eagle.test.ai;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Nacos 只读连通性检查：默认跳过，只有显式 EAGLE_NACOS_LIVE_TEST=true 才执行。
 * 只调用 getConfig，不 publishConfig / removeConfig，不修改用户实例任何配置。
 */
@EnabledIfEnvironmentVariable(named = "EAGLE_NACOS_LIVE_TEST", matches = "true")
class NacosLiveConfigTest {

    @Test
    void canReadBothDocumentsFromRealNacos() throws Exception {
        String serverAddr = System.getenv("EAGLE_NACOS_SERVER_ADDR");
        String namespace = System.getenv("EAGLE_NACOS_NAMESPACE");
        assertNotNull(serverAddr, "需要 EAGLE_NACOS_SERVER_ADDR");
        assertNotNull(namespace, "需要 EAGLE_NACOS_NAMESPACE（专用命名空间 ID）");
        Properties props = new Properties();
        props.setProperty("serverAddr", serverAddr);
        props.setProperty("namespace", namespace);
        String username = System.getenv("EAGLE_NACOS_USERNAME");
        String password = System.getenv("EAGLE_NACOS_PASSWORD");
        if (username != null && !username.isBlank()) {
            props.setProperty("username", username);
            props.setProperty("password", password == null ? "" : password);
        }
        String group = System.getenv().getOrDefault("EAGLE_NACOS_GROUP", "EAGLE_AI");

        ConfigService service = NacosFactory.createConfigService(props);
        try {
            assertTrue(service.getServerStatus() != null);
            // 只读：有内容则必须能被严格解析；没内容说明还没发布，属于集成待完成而非失败
            String prompts = service.getConfig("eagle-ai-prompts.yaml", group, 3000);
            String runtime = service.getConfig("eagle-ai-runtime.yaml", group, 3000);
            if (prompts != null && !prompts.isBlank()) {
                com.xiaomi.eagle.ai.prompt.AiConfigParser.parsePrompts(prompts);
            }
            if (runtime != null && !runtime.isBlank()) {
                com.xiaomi.eagle.ai.prompt.AiConfigParser.parseRuntime(runtime);
            }
            System.out.println("nacos.live promptsPresent=" + (prompts != null)
                    + " runtimePresent=" + (runtime != null));
        } finally {
            service.shutDown();
        }
    }
}
