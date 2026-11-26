package com.xiaomi.eagle.test.ai;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.NacosAiConfigSubscriber;
import com.xiaomi.eagle.config.NacosAiProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 只读订阅器的契约：拉取+监听两份文档、绝不发布、关闭时移除监听并释放线程。
 * 用 Mockito 假 ConfigService，不连接真实 Nacos。
 */
class NacosSubscriberTest {

    private static final String PROMPTS_V1 = """
            schemaVersion: 1
            version: "prompt-v1"
            prompts:
              agent: {role: "角色V1", guidance: "指导", examples: ""}
              analysis: {role: "分析角色", guidance: "分析指导", examples: ""}
            """;

    private static final String PROMPTS_V2 = PROMPTS_V1.replace("prompt-v1", "prompt-v2")
            .replace("角色V1", "角色V2");

    private static final String RUNTIME = """
            schemaVersion: 1
            version: "runtime-v1"
            runtime:
              provider: agentscope
              agentEnabled: true
              model: deepseek-chat
              temperature: 0.2
              maxOutputTokens: 1024
              modelBudgetMs: 20000
              requestTimeoutMs: 25000
              maxToolCalls: 3
              maxModelCalls: 4
              historyTurns: 10
              historyChars: 20000
            """;

    /** 应用在专用线程上异步完成，断言前等待状态收敛，避免读到中间态。 */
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

    private NacosAiProperties nacos() {
        NacosAiProperties props = new NacosAiProperties();
        props.setEnabled(true);
        props.setServerAddr("127.0.0.1:8848");
        props.setNamespace("ns-test");
        return props;
    }

    private AiConfigManager manager() {
        return new AiConfigManager(new AiProperties(), nacos(), AiConfigManager.loadLocalPrompts());
    }

    @Test
    void subscribesReadOnlyAndAppliesBothDocuments() throws Exception {
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"),
                anyLong(), any())).thenReturn(PROMPTS_V1);
        when(service.getConfigAndSignListener(eq("eagle-ai-runtime.yaml"), eq("EAGLE_AI"),
                anyLong(), any())).thenReturn(RUNTIME);
        AiConfigManager manager = manager();

        NacosAiConfigSubscriber subscriber = new NacosAiConfigSubscriber(service, nacos(), manager);
        subscriber.start();

        verify(service, timeout(3000)).getConfigAndSignListener(eq("eagle-ai-prompts.yaml"),
                eq("EAGLE_AI"), eq(2000L), any());
        verify(service, timeout(3000)).getConfigAndSignListener(eq("eagle-ai-runtime.yaml"),
                eq("EAGLE_AI"), eq(2000L), any());
        await(() -> "runtime-v1".equals(manager.current().runtimeDeclaredVersion()));
        assertEquals("prompt-v1", manager.current().promptDeclaredVersion());
        assertEquals("runtime-v1", manager.current().runtimeDeclaredVersion());
        assertEquals("UP", manager.status().get("connectionStatus"));

        verify(service, never()).publishConfig(anyString(), anyString(), anyString());
        verify(service, never()).removeConfig(anyString(), anyString());

        subscriber.close();
        verify(service).removeListener(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"), any());
        verify(service).removeListener(eq("eagle-ai-runtime.yaml"), eq("EAGLE_AI"), any());
    }

    @Test
    void callbackDuringInitialFetchWinsOverStaleReturnValue() throws Exception {
        ConfigService service = mock(ConfigService.class);
        // 模拟 SDK 竞态：注册监听时立刻回调 V2，而同步返回值是较旧的 V1。
        when(service.getConfigAndSignListener(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"),
                anyLong(), any())).thenAnswer(invocation -> {
            Listener listener = invocation.getArgument(3);
            listener.receiveConfigInfo(PROMPTS_V2);
            return PROMPTS_V1;
        });
        when(service.getConfig(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"), anyLong()))
                .thenReturn(PROMPTS_V2);
        when(service.getConfigAndSignListener(eq("eagle-ai-runtime.yaml"), eq("EAGLE_AI"),
                anyLong(), any())).thenReturn(RUNTIME);
        AiConfigManager manager = manager();

        NacosAiConfigSubscriber subscriber = new NacosAiConfigSubscriber(service, nacos(), manager);
        subscriber.start();

        verify(service, timeout(3000)).getConfig(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"),
                anyLong());
        await(() -> "prompt-v2".equals(manager.current().promptDeclaredVersion()));
        assertEquals("prompt-v2", manager.current().promptDeclaredVersion(),
                "旧初始值不能覆盖已注册监听后的新推送");
        assertEquals("角色V2", manager.current().promptBundle().agentRole());
        subscriber.close();
    }

    @Test
    void connectFailureKeepsLocalSnapshotAndReportsDown() throws Exception {
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(anyString(), anyString(), anyLong(), any()))
                .thenThrow(new NacosException(NacosException.SERVER_ERROR, "boom"));
        AiConfigManager manager = manager();
        String localVersion = manager.current().effectiveConfigVersion();

        NacosAiConfigSubscriber subscriber = new NacosAiConfigSubscriber(service, nacos(), manager);
        subscriber.start();

        verify(service, timeout(3000).atLeastOnce()).getConfigAndSignListener(anyString(),
                anyString(), anyLong(), any());
        await(() -> "DOWN".equals(manager.status().get("connectionStatus")));
        assertEquals("DOWN", manager.status().get("connectionStatus"));
        assertEquals("CONNECT_FAILED", manager.status().get("connectionReason"));
        assertEquals(localVersion, manager.current().effectiveConfigVersion());
        subscriber.close();
    }

    @Test
    void invalidPushKeepsPreviousValidVersion() throws Exception {
        ConfigService service = mock(ConfigService.class);
        when(service.getConfigAndSignListener(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"),
                anyLong(), any())).thenReturn(PROMPTS_V1);
        when(service.getConfigAndSignListener(eq("eagle-ai-runtime.yaml"), eq("EAGLE_AI"),
                anyLong(), any())).thenReturn(RUNTIME);
        AiConfigManager manager = manager();
        NacosAiConfigSubscriber subscriber = new NacosAiConfigSubscriber(service, nacos(), manager);
        subscriber.start();
        verify(service, timeout(3000)).getConfigAndSignListener(eq("eagle-ai-prompts.yaml"),
                eq("EAGLE_AI"), anyLong(), any());

        ArgumentCaptor<Listener> captor = ArgumentCaptor.forClass(Listener.class);
        verify(service).getConfigAndSignListener(eq("eagle-ai-prompts.yaml"), eq("EAGLE_AI"),
                anyLong(), captor.capture());
        captor.getValue().receiveConfigInfo("schemaVersion: 1\nversion: bad\n");
        await(() -> "MISSING_FIELD".equals(manager.status().get("lastRejectedReason")));
        assertEquals("MISSING_FIELD", manager.status().get("lastRejectedReason"));
        assertEquals("prompt-v1", manager.current().promptDeclaredVersion());
        assertTrue((Boolean) manager.status().get("enabled"));
        subscriber.close();
    }
}
