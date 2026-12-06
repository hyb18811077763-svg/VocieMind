package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.AiExecutionState;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AllToolsDeniedEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * AgentScope 2.0.4 {@link MiddlewareBase} 实现：
 * 在 ReActAgent Acting 阶段原生拦截未获 G2 {@link RoutePlan} 授权的专家角色、工具白名单、
 * 写操作及取消/预算状态，并与确定性 {@link G3ToolSecurityMiddleware} 共用同一份授权策略。
 */
@Slf4j
public class G3AgentScopeMiddleware implements MiddlewareBase {

    private static final Set<String> WRITE_TOOLS = Set.of("save_on_demand_report", "register_monitor_task");

    private final RoutePlan routePlan;
    private final ExpertRole activeRole;
    private final AiExecutionState state;

    public G3AgentScopeMiddleware(RoutePlan routePlan, ExpertRole activeRole, AiExecutionState state) {
        this.routePlan = routePlan;
        this.activeRole = activeRole;
        this.state = state;
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext runtimeContext, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (input == null || input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }
        List<ToolUseBlock> allowed = new ArrayList<>();
        List<ToolUseBlock> denied = new ArrayList<>();
        for (ToolUseBlock call : input.toolCalls()) {
            String toolName = call == null ? null : call.getName();
            String code = denyReason(toolName);
            if (code == null) {
                allowed.add(call);
            } else {
                denied.add(call);
                if (state != null) {
                    state.recordTool(toolName == null ? "unknown" : toolName, false, code, "agentscope_middleware");
                }
                log.warn("agentscope middleware denied tool={} role={} planVersion={} code={}",
                        toolName, activeRole, routePlan == null ? null : routePlan.planVersion(), code);
            }
        }
        if (allowed.isEmpty() && !denied.isEmpty()) {
            return Flux.just(new AllToolsDeniedEvent(denied));
        }
        if (!denied.isEmpty()) {
            return next.apply(new ActingInput(allowed));
        }
        return next.apply(input);
    }

    String denyReason(String toolName) {
        if (routePlan == null) {
            return "NO_ROUTE_PLAN";
        }
        if (activeRole != null && !routePlan.allowsExpert(activeRole)) {
            return "EXPERT_NOT_AUTHORIZED";
        }
        if (toolName == null || !routePlan.allowsTool(toolName)) {
            return "TOOL_NOT_WHITELISTED";
        }
        if (WRITE_TOOLS.contains(toolName) && !routePlan.writeAuthorized()) {
            return "WRITE_NOT_AUTHORIZED";
        }
        if (state != null && !state.usable()) {
            return state.blockReason() == null ? "BUDGET_EXHAUSTED" : state.blockReason();
        }
        if (routePlan.budget() != null && !routePlan.budget().usable()) {
            return "BUDGET_EXHAUSTED";
        }
        return null;
    }
}
