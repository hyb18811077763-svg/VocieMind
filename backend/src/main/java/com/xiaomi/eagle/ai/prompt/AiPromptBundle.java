package com.xiaomi.eagle.ai.prompt;

/**
 * 提示词包：远端 / 本地同一结构，只有 role/guidance/examples 三段业务措辞可调。
 *
 * <p>安全协议、工具白名单、证据与占位符规则不在这个对象里，见 {@link AiPromptProtocol}；
 * 因此即使远端把 examples 清空，也不会丢掉「只输出 JSON、数字必须引用证据」这些硬要求。
 *
 * @param schemaVersion 文档结构版本，首期固定 1
 * @param version       人工声明版本（1～64 字符，仅用于追溯）
 */
public record AiPromptBundle(int schemaVersion,
                             String version,
                             String agentRole,
                             String agentGuidance,
                             String agentExamples,
                             String analysisRole,
                             String analysisGuidance,
                             String analysisExamples) {

    public static final int SCHEMA_VERSION = 1;

    public AiPromptBundle {
        agentExamples = agentExamples == null ? "" : agentExamples;
        analysisExamples = analysisExamples == null ? "" : analysisExamples;
    }
}
