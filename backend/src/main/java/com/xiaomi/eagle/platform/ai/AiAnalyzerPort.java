package com.xiaomi.eagle.platform.ai;

/**
 * AI 分析端口。现有 /api/ai/* 仍走 Java 适配器与 H2 缓存；
 * 本端口给后续 Python FastAPI 预留同一合同，用配置开关切换。
 */
public interface AiAnalyzerPort {

    String provider();

    /**
     * 带预算上下文的调用。生产实现必须显式实现：
     * 不允许再用「默认退回无上下文实现」把 context 静默丢弃（那会绕过并发门控与截止时间）。
     */
    AnalyzeResponse analyze(AnalyzeRequest request,
                            com.xiaomi.eagle.ai.agentscope.AiRunContext context);

    /** 供状态接口使用，不打模型。 */
    default boolean ready() {
        return true;
    }
}
