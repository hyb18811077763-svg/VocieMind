package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

/**
 * 可信事实装配端口：把引擎返回的 Java 组装字段重组成 G4 可用的事实。
 *
 * <p>生产实现会再向 L6 指标服务取一份权威数值（同一 QueryContext），并用 MetricPolicy
 * 判定 T002 是否触发；测试实现直接构造事实，从而不连接 ES/DeepSeek。
 */
public interface AiFactsAssembler {

    AiV2Models.TrustedFacts assemble(AiV2Models.PinnedRoute route, AiV2Models.EngineAnswer answer,
                                     AiExecutionState state, AiRunContext context);
}
