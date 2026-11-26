package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiPromptComposer;
import com.xiaomi.eagle.config.NacosAiProperties;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 组合提示词与状态查询的边界：协议不能被空业务措辞挤掉，
 * 证据占位符不被当成模板变量替换，状态里没有凭据与提示词正文。
 */
class AiPromptComposerTest {

    private final AiPromptComposer composer = new AiPromptComposer();

    private AiConfigManager manager(String prompts) {
        AiConfigManager manager = new AiConfigManager(new AiProperties(), new NacosAiProperties(),
                AiConfigManager.loadLocalPrompts());
        manager.applyPrompts(prompts);
        return manager;
    }

    private String prompts(String role, String guidance, String examples) {
        return """
                schemaVersion: 1
                version: "prompt-v1"
                prompts:
                  agent:
                    role: "%s"
                    guidance: "%s"
                    examples: "%s"
                  analysis:
                    role: "分析"
                    guidance: "分析指导"
                    examples: ""
                """.formatted(role, guidance, examples);
    }

    @Test
    void emptyBusinessGuidanceStillKeepsFixedProtocol() {
        String composed = composer.composeAgent(
                manager(prompts("角色", "  ", "")).current());
        assertTrue(composed.contains("角色"));
        assertTrue(composed.contains("不可修改的协议"), "业务措辞为空也不能删掉固定协议");
        assertTrue(composed.contains("JSON"));
    }

    @Test
    void placeholdersAreKeptLiteral() {
        String composed = composer.composeAgent(manager(prompts("角色",
                "引用写作 {{e1:/today/badRate}} 的形式", "")).current());
        assertTrue(composed.contains("{{e1:/today/badRate}}"), "占位符必须原样保留，不做模板替换");
    }

    @Test
    void analysisPromptUsesAnalysisWording() {
        String composed = composer.composeAnalysis(manager(prompts("角色", "指导", "")).current());
        assertTrue(composed.contains("分析"));
        assertTrue(composed.contains("不可修改的协议"));
    }

    @Test
    void statusHasNoCredentialsOrPromptText() {
        AiConfigManager manager = manager(prompts("内部角色措辞", "指导", ""));
        Map<String, Object> status = manager.status();
        assertTrue(status.containsKey("effectiveConfigVersion"));
        assertTrue(status.containsKey("connectionStatus"));
        assertFalse(status.containsKey("password"));
        assertFalse(status.containsKey("username"));
        assertFalse(status.containsKey("serverAddr"));
        String text = status.toString();
        assertFalse(text.contains("内部角色措辞"), "状态接口不能暴露提示词正文");
        assertFalse(text.contains("sk-"));
    }
}
