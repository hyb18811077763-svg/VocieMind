package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.config.NacosAiProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 原子快照语义：请求固定旧版本、相同内容幂等、坏配置保留旧版、回滚可生效、
 * 两份文档独立更新且不丢另一份。
 */
class AiConfigSnapshotTest {

    private AiConfigManager manager() {
        AiProperties props = new AiProperties();
        NacosAiProperties nacos = new NacosAiProperties();
        return new AiConfigManager(props, nacos, AiConfigManager.loadLocalPrompts());
    }

    private String prompts(String version, String role) {
        return """
                schemaVersion: 1
                version: "%s"
                prompts:
                  agent:
                    role: "%s"
                    guidance: "指导"
                    examples: ""
                  analysis:
                    role: "分析角色"
                    guidance: "分析指导"
                    examples: ""
                """.formatted(version, role);
    }

    private String runtime(String version, double temperature, int maxTokens) {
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
    void localBootstrapIsUsableWithoutNacos() {
        AiConfigManager manager = manager();
        AiConfigSnapshot snapshot = manager.current();
        assertEquals(AiConfigSnapshot.SOURCE_LOCAL, snapshot.promptsSource());
        assertEquals("local-v1", snapshot.promptDeclaredVersion());
        assertEquals("runtime-local", snapshot.runtimeDeclaredVersion());
        assertEquals(28, snapshot.effectiveConfigVersion().length());
        assertFalse(manager.status().containsKey("password"));
    }

    @Test
    void inFlightSnapshotIsNotChangedByLaterPush() {
        AiConfigManager manager = manager();
        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        manager.applyRuntime(runtime("runtime-v1", 0.1, 512));
        AiConfigSnapshot pinned = manager.current();

        manager.applyPrompts(prompts("prompt-v2", "角色V2"));
        manager.applyRuntime(runtime("runtime-v2", 0.7, 1024));

        assertEquals("角色V1", pinned.promptBundle().agentRole());
        assertEquals(0.1d, pinned.runtimeSettings().temperature());
        assertNotEquals(pinned.effectiveConfigVersion(), manager.current().effectiveConfigVersion());
        assertEquals("角色V2", manager.current().promptBundle().agentRole());
    }

    @Test
    void sameContentIsIdempotentButTextChangeIsNot() {
        AiConfigManager manager = manager();
        AiConfigManager.ApplyResult first = manager.applyPrompts(prompts("prompt-v1", "角色"));
        assertTrue(first.applied());
        String version = manager.current().effectiveConfigVersion();

        AiConfigManager.ApplyResult again = manager.applyPrompts(prompts("prompt-v1", "角色"));
        assertFalse(again.applied());
        assertEquals("IDEMPOTENT", again.reason());
        assertEquals(version, manager.current().effectiveConfigVersion());

        // 人工 version 不变但正文变了：必须换 effective 版本，避免缓存误命中
        AiConfigManager.ApplyResult changed = manager.applyPrompts(prompts("prompt-v1", "角色 "));
        assertTrue(changed.applied());
        assertNotEquals(version, manager.current().effectiveConfigVersion());
    }

    @Test
    void invalidContentKeepsLastValidVersionAndRecordsReason() {
        AiConfigManager manager = manager();
        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        String before = manager.current().effectiveConfigVersion();

        AiConfigManager.ApplyResult bad = manager.applyPrompts("schemaVersion: 1\nversion: p1\n");
        assertFalse(bad.applied());
        assertEquals("MISSING_FIELD", bad.reason());
        assertEquals(before, manager.current().effectiveConfigVersion());
        assertEquals("MISSING_FIELD", manager.status().get("lastRejectedReason"));
        assertNotNull(manager.status().get("lastRejectedAt"));
    }

    @Test
    void emptyDeletionDoesNotDisableAi() {
        AiConfigManager manager = manager();
        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        String before = manager.current().effectiveConfigVersion();
        assertFalse(manager.applyPrompts("").applied());
        assertEquals(before, manager.current().effectiveConfigVersion());
    }

    @Test
    void twoDocumentsUpdateIndependently() {
        AiConfigManager manager = manager();
        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        manager.applyRuntime(runtime("runtime-v1", 0.2, 768));
        assertEquals("prompt-v1", manager.current().promptDeclaredVersion());
        assertEquals("runtime-v1", manager.current().runtimeDeclaredVersion());

        manager.applyRuntime(runtime("runtime-v2", 0.5, 2048));
        assertEquals("prompt-v1", manager.current().promptDeclaredVersion(), "运行参数更新不能丢掉提示词");
        assertEquals("runtime-v2", manager.current().runtimeDeclaredVersion());
    }

    @Test
    void rollbackToOldContentBecomesEffectiveAgain() {
        AiConfigManager manager = manager();
        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        String v1 = manager.current().effectiveConfigVersion();
        manager.applyPrompts(prompts("prompt-v2", "角色V2"));
        assertNotEquals(v1, manager.current().effectiveConfigVersion());

        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        assertEquals(v1, manager.current().effectiveConfigVersion(), "回滚同内容应得到同版本，可复用旧缓存");
    }

    @Test
    void snapshotKeepsSameInstancesOnRepeatedReads() {
        AiConfigManager manager = manager();
        AiConfigSnapshot first = manager.current();
        AiConfigSnapshot second = manager.current();
        assertSame(first, second, "没有更新时每次读取必须是同一快照");
        assertSame(first.promptBundle(), second.promptBundle());
        assertNull(manager.status().get("promptText"));
    }
}
