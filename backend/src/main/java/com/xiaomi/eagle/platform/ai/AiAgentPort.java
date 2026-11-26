package com.xiaomi.eagle.platform.ai;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

/**
 * 工具问答端口：AgentScope 实现是唯一生产实现。
 *
 * <p>返回 UNAVAILABLE 时调用方必须回退现有规则问答，不能再悄悄请求旧 Python 服务。
 */
public interface AiAgentPort {

    String provider();

    boolean ready();

    /**
     * 唯一入口：必须带上下文，调用方先用 AiRunCoordinator 拿名额并设定截止时间。
     * 不提供无 context 的默认实现，避免生产路径绕过门控。
     */
    AgentAskResponse ask(AgentAskRequest request, AiRunContext context);
}
