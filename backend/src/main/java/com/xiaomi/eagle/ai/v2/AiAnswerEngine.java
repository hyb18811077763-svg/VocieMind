package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

/**
 * 既有问答引擎端口（生产实现 = 迁移问答链路 + 原引擎兜底，不新建第二套）。
 *
 * <p>一次请求只允许调用一次 {@link #answer}：ReActAgent 的轮次在引擎内部完成，
 * 内核只关心「这轮给了什么可信结果」，不再开第二个 Agent 做补答。
 */
public interface AiAnswerEngine {

    AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request, AiRunContext context,
                                   AiExecutionState state);
}
