package com.xiaomi.eagle.test.ai;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.NacosAiConfigSubscriber;
import com.xiaomi.eagle.config.NacosAiProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布节奏验收（不连真实 Nacos、不重启应用）：
 * V1 → V2 → 坏配置 → 回滚 V1 → 远端失联，逐步检查
 * 「新请求用新版本、在途请求保持旧版本、坏配置被拒、断线保留最后有效版本、回滚可复用旧缓存」。
 */
class NacosConfigLifecycleTest {

    private static final String PROMPTS_V1 = prompts("prompt-v1", "编辑角色V1", 0.1, 512);
    private static final String PROMPTS_V2 = prompts("prompt-v2", "编辑角色V2", 0.6, 2048);

    private static String prompts(String version, String role, double temperature, int maxTokens) {
        return """
                schemaVersion: 1
                version: "%s"
                prompts:
                  agent: {role: "%s", guidance: "指导", examples: ""}
                  analysis: {role: "分析", guidance: "分析指导", examples: ""}
                """.formatted(version, role);
    }

    private static String runtime(String version, double temperature, int maxTokens) {
        return """
                schemaVersion: 1
                version: "%s"
                runtime:
                  provider: agentscope
                  agentEnabled: true
                  model: deepseek-chat
                  temperature: %.1f
                  maxOutputTokens: %d
                  modelBudgetMs: 20000
                  requestTimeoutMs: 25000
                  maxToolCalls: 3
                  maxModelCalls: 4
                  historyTurns: 10
                  historyChars: 20000
                """.formatted(version, temperature, maxTokens);
    }

    @Test
    void publishUpgradeBadConfigRollbackAndDisconnect() throws Exception {
        Map<String, Listener> listeners = new ConcurrentHashMap<>();
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(anyString(), eq("EAGLE_AI"), anyLong(), any()))
                .thenAnswer(invocation -> {
                    String dataId = invocation.getArgument(0);
                    listeners.put(dataId, invocation.getArgument(3));
                    return "eagle-ai-prompts.yaml".equals(dataId)
                            ? prompts("prompt-v1", "编辑角色V1", 0.1, 512)
                            : runtime("runtime-v1", 0.1, 512);
                });
        NacosAiProperties nacos = new NacosAiProperties();
        nacos.setEnabled(true);
        nacos.setServerAddr("127.0.0.1:8848");
        nacos.setNamespace("ns-test");
        AiProperties props = new AiProperties();
        AiConfigManager manager = new AiConfigManager(props, nacos, AiConfigManager.loadLocalPrompts());
        NacosAiConfigSubscriber subscriber = new NacosAiConfigSubscriber(service, nacos, manager);
        subscriber.start();
        verify(service, timeout(3000)).getConfigAndSignListener(eq("eagle-ai-runtime.yaml"),
                eq("EAGLE_AI"), anyLong(), any());
        await(() -> "runtime-v1".equals(manager.current().runtimeDeclaredVersion()));

        AiRunCoordinator coordinator = new AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4, manager);

        // 1) V1：请求 A 进来并固定快照
        AiConfigSnapshot snapshotA = manager.current();
        AiRunContext ctxA = coordinator.newContext("req-a", "owner", null,
                System.currentTimeMillis(), null);
        String versionV1 = snapshotA.effectiveConfigVersion();

        // 2) 发布 V2：新请求看到 V2，A 仍是 V1
        listeners.get("eagle-ai-prompts.yaml").receiveConfigInfo(PROMPTS_V2);
        listeners.get("eagle-ai-runtime.yaml").receiveConfigInfo(runtime("runtime-v2", 0.6, 2048));
        AiConfigSnapshot snapshotB = manager.current();
        AiRunContext ctxB = coordinator.newContext("req-b", "owner", null,
                System.currentTimeMillis(), null);
        assertNotEquals(versionV1, snapshotB.effectiveConfigVersion());
        assertEquals("编辑角色V2", snapshotB.promptBundle().agentRole());
        assertEquals(0.6d, snapshotB.runtimeSettings().temperature());
        assertEquals("编辑角色V1", ctxA.config().promptBundle().agentRole(), "在途请求必须保持 V1");
        assertEquals(0.1d, ctxA.config().runtimeSettings().temperature());
        assertEquals("编辑角色V2", ctxB.config().promptBundle().agentRole());

        // 3) 坏配置：整份拒绝，仍用 V2
        String versionV2 = snapshotB.effectiveConfigVersion();
        listeners.get("eagle-ai-prompts.yaml").receiveConfigInfo("schemaVersion: 1\nversion: bad\n");
        assertEquals(versionV2, manager.current().effectiveConfigVersion());
        assertEquals("MISSING_FIELD", manager.status().get("lastRejectedReason"));

        // 4) 回滚 V1：允许回退，版本号与旧值一致（可复用旧缓存）
        listeners.get("eagle-ai-prompts.yaml").receiveConfigInfo(PROMPTS_V1);
        listeners.get("eagle-ai-runtime.yaml").receiveConfigInfo(runtime("runtime-v1", 0.1, 512));
        assertEquals(versionV1, manager.current().effectiveConfigVersion(), "回滚必须生效且版本可复现");
        assertEquals("编辑角色V1", manager.current().promptBundle().agentRole());

        // 5) 远端失联：保留最后有效内存版本，不退回默认值
        manager.markConnectionDown("CONNECT_FAILED");
        assertEquals("DOWN", manager.status().get("connectionStatus"));
        assertEquals(versionV1, manager.current().effectiveConfigVersion());
        assertEquals(AiConfigSnapshot.SOURCE_NACOS, manager.current().promptsSource());
        assertTrue(manager.current().promptDeclaredVersion().startsWith("prompt-"));
        subscriber.close();
    }

    private void await(java.util.function.BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
