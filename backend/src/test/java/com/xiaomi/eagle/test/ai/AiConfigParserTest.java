package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.prompt.AiConfigException;
import com.xiaomi.eagle.ai.prompt.AiConfigParser;
import com.xiaomi.eagle.ai.prompt.AiPromptBundle;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置解析的严格性：宁可整份拒绝，也不接受错类型、越界、未知键、重复键或凭证字段。
 * 这些用例不启动 Spring，也不连 Nacos。
 */
class AiConfigParserTest {

    private static final String PROMPTS = """
            schemaVersion: 1
            version: "prompt-v1"
            prompts:
              agent:
                role: "角色"
                guidance: "指导"
                examples: ""
              analysis:
                role: "分析角色"
                guidance: "分析指导"
                examples: ""
            """;

    private static final String RUNTIME = """
            schemaVersion: 1
            version: "runtime-v1"
            runtime:
              provider: agentscope
              agentEnabled: true
              model: deepseek-chat
              temperature: 0.3
              maxOutputTokens: 1024
              modelBudgetMs: 20000
              requestTimeoutMs: 25000
              maxToolCalls: 3
              maxModelCalls: 4
              historyTurns: 10
              historyChars: 20000
            """;

    @Test
    void parsesValidPromptsAndRuntime() {
        AiPromptBundle bundle = AiConfigParser.parsePrompts(PROMPTS);
        assertEquals("prompt-v1", bundle.version());
        assertEquals("角色", bundle.agentRole());
        AiRuntimeSettings runtime = AiConfigParser.parseRuntime(RUNTIME);
        assertEquals("agentscope", runtime.provider());
        assertEquals(0.3d, runtime.temperature());
        assertEquals(1024, runtime.maxOutputTokens());
    }

    @Test
    void rejectsEmptyNullAndNonMapping() {
        assertReason("EMPTY_CONFIG", () -> AiConfigParser.parsePrompts(""));
        assertReason("EMPTY_CONFIG", () -> AiConfigParser.parsePrompts(null));
        assertReason("EMPTY_CONFIG", () -> AiConfigParser.parsePrompts("- a\n- b\n"));
    }

    @Test
    void rejectsDuplicateKeys() {
        String dup = PROMPTS.replace("version: \"prompt-v1\"", "version: \"prompt-v1\"\nversion: \"prompt-v2\"");
        assertReason("YAML_INVALID", () -> AiConfigParser.parsePrompts(dup));
    }

    @Test
    void rejectsUnknownFields() {
        String unknown = PROMPTS.replace("prompts:", "extraFlag: 1\nprompts:");
        assertReason("UNKNOWN_FIELD", () -> AiConfigParser.parsePrompts(unknown));
        String unknownRuntime = RUNTIME.replace("historyChars: 20000", "historyChars: 20000\n  someFlag: x");
        assertReason("UNKNOWN_FIELD", () -> AiConfigParser.parseRuntime(unknownRuntime));
    }

    @Test
    void rejectsCredentialFieldsAnywhere() {
        String withKey = PROMPTS.replace("examples: \"\"", "examples: \"\"\n    apiKey: \"sk-test\"");
        assertReason("CREDENTIAL_FIELD", () -> AiConfigParser.parsePrompts(withKey));
        String upper = RUNTIME.replace("historyChars: 20000", "historyChars: 20000\n  Password: x");
        assertReason("CREDENTIAL_FIELD", () -> AiConfigParser.parseRuntime(upper));
    }

    @Test
    void rejectsWrongTypesAndBooleanAsString() {
        assertReason("TYPE_MISMATCH", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("agentEnabled: true", "agentEnabled: \"true\"")));
        assertReason("TYPE_MISMATCH", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("temperature: 0.3", "temperature: \"0.3\"")));
        assertReason("TYPE_MISMATCH", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("maxOutputTokens: 1024", "maxOutputTokens: many")));
        String missingRole = """
                schemaVersion: 1
                version: "p1"
                prompts:
                  agent:
                    guidance: "指导"
                  analysis:
                    role: "分析"
                    guidance: "分析指导"
                """;
        assertReason("MISSING_FIELD", () -> AiConfigParser.parsePrompts(missingRole));
    }

    @Test
    void rejectsOutOfRangeAndNan() {
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("temperature: 0.3", "temperature: 1.5")));
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("maxOutputTokens: 1024", "maxOutputTokens: 8192")));
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("maxToolCalls: 3", "maxToolCalls: 13")));
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("provider: agentscope", "provider: openai")));
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("model: deepseek-chat", "model: gpt-4o")));
        assertReason("TYPE_MISMATCH", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("temperature: 0.3", "temperature: .NaN")));
    }

    @Test
    void requestTimeoutMustExceedModelBudget() {
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parseRuntime(
                RUNTIME.replace("requestTimeoutMs: 25000", "requestTimeoutMs: 20500")));
    }

    @Test
    void rejectsHugeDocumentsAndLongText() {
        String huge = "schemaVersion: 1\n# " + "x".repeat(70_000);
        assertReason("TOO_LARGE", () -> AiConfigParser.parsePrompts(huge));
        String longText = PROMPTS.replace("角色", "角".repeat(8001));
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parsePrompts(longText));
    }

    @Test
    void allowsSixtyFourCharVersionButRejectsIllegalChars() {
        String v64 = "a".repeat(64);
        assertEquals(v64, AiConfigParser.parsePrompts(
                PROMPTS.replace("prompt-v1", v64)).version());
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parsePrompts(
                PROMPTS.replace("prompt-v1", "带中文")));
        assertReason("OUT_OF_RANGE", () -> AiConfigParser.parsePrompts(
                PROMPTS.replace("prompt-v1", "a".repeat(65))));
    }

    @Test
    void contentHashIgnoresCommentsAndKeyOrderButNotText() {
        String commented = "# 顶部注释\n" + PROMPTS.replace("version: \"prompt-v1\"",
                "version: \"prompt-v1\"  # 行尾注释");
        String h1 = AiConfigParser.promptHash(AiConfigParser.parsePrompts(PROMPTS));
        String h2 = AiConfigParser.promptHash(AiConfigParser.parsePrompts(commented));
        assertEquals(h1, h2, "注释不应改变内容哈希");
        String changed = AiConfigParser.promptHash(AiConfigParser.parsePrompts(
                PROMPTS.replace("角色", "角色 ")));
        assertNotEquals(h1, changed, "正文空格变化必须换哈希");
    }

    @Test
    void effectiveVersionIsTwentyEightCharsAndStable() {
        AiPromptBundle bundle = AiConfigParser.parsePrompts(PROMPTS);
        AiRuntimeSettings runtime = AiConfigParser.parseRuntime(RUNTIME);
        String v1 = com.xiaomi.eagle.ai.prompt.AiCanonicalJson.effectiveVersion(
                AiConfigParser.promptHash(bundle), AiConfigParser.runtimeHash(runtime));
        String v2 = com.xiaomi.eagle.ai.prompt.AiCanonicalJson.effectiveVersion(
                AiConfigParser.promptHash(bundle), AiConfigParser.runtimeHash(runtime));
        assertEquals(v1, v2);
        assertEquals(28, v1.length());
        assertTrue(v1.startsWith("nc1-"));
    }

    private void assertReason(String code, Runnable call) {
        AiConfigException e = assertThrows(AiConfigException.class, call::run);
        assertEquals(code, e.reasonCode());
    }
}
