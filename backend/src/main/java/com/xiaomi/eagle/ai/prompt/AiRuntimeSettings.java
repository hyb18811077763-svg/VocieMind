package com.xiaomi.eagle.ai.prompt;

/**
 * 一组可热更新的 AI 运行参数（不可变）。
 *
 * <p>范围校验在这里只做「字段是否被允许」的最终判断，真正的硬上限常量写在
 * {@link AiConfigParser}，避免出现「配置改大 → 代码跟着放宽」的错觉。
 *
 * @param version             人工声明版本，仅追溯用
 * @param provider            agentscope / rule
 * @param agentEnabled        仅控制 agent 工具问答；分析说明仍按 provider
 * @param model               首期只允许 deepseek-chat
 * @param temperature         0～1
 * @param maxOutputTokens     128～4096
 * @param modelBudgetMs       单请求模型+工具预算 2000～20000
 * @param requestTimeoutMs    整次请求预算 modelBudgetMs+1000～25000
 * @param maxToolCalls        1～3
 * @param maxModelCalls       1～4
 * @param historyTurns        1～10 轮
 * @param historyChars        2000～20000 字符
 */
public record AiRuntimeSettings(String version,
                                String provider,
                                boolean agentEnabled,
                                String model,
                                double temperature,
                                int maxOutputTokens,
                                long modelBudgetMs,
                                long requestTimeoutMs,
                                int maxToolCalls,
                                int maxModelCalls,
                                int historyTurns,
                                int historyChars) {

    /** 本地启动参数声明版本：没有远端时期望在运行记录里看到这个值。 */
    public static final String LOCAL_VERSION = "runtime-local";

    /** 从本地 application.yml 的 AiProperties 建立同构参数，字段含义与远端一致。 */
    public static AiRuntimeSettings fromLocal(String provider, boolean agentEnabled, String model,
                                              long modelBudgetMs, long requestTimeoutMs,
                                              int maxToolCalls, int maxModelCalls,
                                              int historyTurns, int historyChars) {
        return new AiRuntimeSettings(LOCAL_VERSION, provider, agentEnabled, model,
                0.0d, 2048, modelBudgetMs, requestTimeoutMs,
                maxToolCalls, maxModelCalls, historyTurns, historyChars);
    }

    public boolean agentscope() {
        return "agentscope".equals(provider);
    }
}
