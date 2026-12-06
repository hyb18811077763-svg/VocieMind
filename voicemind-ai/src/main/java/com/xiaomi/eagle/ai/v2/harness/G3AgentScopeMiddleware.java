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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * AgentScope 2.0.4 原生 {@link MiddlewareBase} 安全拦截器（G3 委托与工具边界）：
 * <ul>
 *   <li><b>阶段一草案模式（{@link Mode#STAGE1_DRAFT}）</b>：一律拒绝所有工具与子 Agent 调用，确保规划阶段 0 工具、0 委托；</li>
 *   <li><b>阶段二主控模式（{@link Mode#HARNESS_CONTROLLER}）</b>：仅开放原生 {@code agent_spawn}、{@code agent_send}、
 *       {@code agent_list} 与 {@code finalize_answer}，在每次委托前校验专家 ID、G2 {@link RoutePlan} 授权角色、
 *       计划版本、T2 单专家上限、禁止脱离请求生命周期的后台异步执行（{@code timeout_seconds=0}）以及剩余共享预算；</li>
 *   <li><b>叶子专家模式（{@link Mode#SPECIALIST}）</b>：禁止任何递归委托（拦截 {@code agent_spawn/agent_send}），
 *       并严格校验该专家所属工具白名单、写操作授权与取消/预算状态。</li>
 * </ul>
 */
@Slf4j
public class G3AgentScopeMiddleware implements MiddlewareBase {

    public enum Mode {
        STAGE1_DRAFT,
        HARNESS_CONTROLLER,
        SPECIALIST
    }

    public static final String AGENT_ID_DATA = "data_agent";
    public static final String AGENT_ID_EVIDENCE = "evidence_agent";
    public static final String AGENT_ID_INSPECTION = "inspection_agent";
    public static final String AGENT_ID_ACTION = "action_agent";

    private static final Set<String> WRITE_TOOLS = Set.of("save_on_demand_report", "register_monitor_task");
    private static final Set<String> DELEGATION_TOOLS = Set.of("agent_spawn", "agent_send", "agent_list");
    private static final Set<String> CONTROLLER_TOOLS = Set.of("agent_spawn", "agent_send", "agent_list", "finalize_answer");

    private final Mode mode;
    private final RoutePlan routePlan;
    private final ExpertRole activeRole;
    private final AiExecutionState state;
    private final ResultRegistry registry;

    /** 兼容构造器：默认作为叶子专家（SPECIALIST）模式运行。 */
    public G3AgentScopeMiddleware(RoutePlan routePlan, ExpertRole activeRole, AiExecutionState state) {
        this(Mode.SPECIALIST, routePlan, activeRole, state, null);
    }

    private G3AgentScopeMiddleware(Mode mode,
                                   RoutePlan routePlan,
                                   ExpertRole activeRole,
                                   AiExecutionState state,
                                   ResultRegistry registry) {
        this.mode = mode == null ? Mode.SPECIALIST : mode;
        this.routePlan = routePlan;
        this.activeRole = activeRole;
        this.state = state;
        this.registry = registry;
    }

    public static G3AgentScopeMiddleware forStage1Draft(AiExecutionState state) {
        return new G3AgentScopeMiddleware(Mode.STAGE1_DRAFT, null, null, state, null);
    }

    public static G3AgentScopeMiddleware forHarnessController(RoutePlan routePlan,
                                                              AiExecutionState state,
                                                              ResultRegistry registry) {
        return new G3AgentScopeMiddleware(Mode.HARNESS_CONTROLLER, routePlan, null, state, registry);
    }

    public static G3AgentScopeMiddleware forSpecialist(RoutePlan routePlan,
                                                       ExpertRole activeRole,
                                                       AiExecutionState state) {
        return new G3AgentScopeMiddleware(Mode.SPECIALIST, routePlan, activeRole, state, null);
    }

    public static ExpertRole resolveRole(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return null;
        }
        return switch (agentId.trim().toLowerCase(Locale.ROOT)) {
            case AGENT_ID_DATA -> ExpertRole.DATA_AGENT;
            case AGENT_ID_EVIDENCE -> ExpertRole.EVIDENCE_AGENT;
            case AGENT_ID_INSPECTION -> ExpertRole.INSPECTION_AGENT;
            case AGENT_ID_ACTION -> ExpertRole.ACTION_AGENT;
            default -> null;
        };
    }

    public static String agentIdFor(ExpertRole role) {
        if (role == null) {
            return "";
        }
        return switch (role) {
            case DATA_AGENT -> AGENT_ID_DATA;
            case EVIDENCE_AGENT -> AGENT_ID_EVIDENCE;
            case INSPECTION_AGENT -> AGENT_ID_INSPECTION;
            case ACTION_AGENT -> AGENT_ID_ACTION;
        };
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
            String code = evaluateCall(call);
            if (code == null) {
                allowed.add(call);
            } else {
                denied.add(call);
                if (state != null) {
                    state.recordTool(toolName == null ? "unknown" : toolName, false, code, "agentscope_middleware:" + mode.name());
                }
                log.warn("harness.g3.denied mode={} tool={} role={} planVersion={} code={}",
                        mode, toolName, activeRole, routePlan == null ? null : routePlan.planVersion(), code);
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

    private String evaluateCall(ToolUseBlock call) {
        if (call == null || call.getName() == null) {
            return "EMPTY_TOOL_CALL";
        }
        return switch (mode) {
            case STAGE1_DRAFT -> "STAGE1_TOOL_FORBIDDEN";
            case HARNESS_CONTROLLER -> evaluateControllerCall(call);
            case SPECIALIST -> denyReason(call.getName());
        };
    }

    private String evaluateControllerCall(ToolUseBlock call) {
        String toolName = call.getName();
        // ① 主控层只允许调用原生委托工具与最终汇总工具，禁止绕过子专家直接调底层业务工具或宿主机工具。
        if (!CONTROLLER_TOOLS.contains(toolName)) {
            return "CONTROLLER_DIRECT_TOOL_FORBIDDEN";
        }
        if (routePlan == null) {
            return "NO_ROUTE_PLAN";
        }
        if (state != null && !state.usable()) {
            return state.blockReason() == null ? "BUDGET_EXHAUSTED" : state.blockReason();
        }
        if (routePlan.budget() != null && !routePlan.budget().usable()) {
            return "BUDGET_EXHAUSTED";
        }
        if ("finalize_answer".equals(toolName) || "agent_list".equals(toolName)) {
            return null;
        }

        Map<String, Object> args = call.getInput() == null ? Map.of() : call.getInput();
        String reqId = (state != null && state.context() != null) ? state.context().requestId() : "unknown";

        if ("agent_spawn".equals(toolName)) {
            String rawAgentId = stringArg(args, "agent_id");
            ExpertRole targetRole = resolveRole(rawAgentId);
            // ② 校验专家 ID 合法性与 G2 RoutePlan 批准范围（自动拦截内置 general-purpose 或未获批专家）。
            if (targetRole == null) {
                recordDelegation("agent_spawn", rawAgentId, null, false, "UNKNOWN_SUBAGENT_ID", reqId);
                return "UNKNOWN_SUBAGENT_ID";
            }
            if (!routePlan.allowsExpert(targetRole)) {
                recordDelegation("agent_spawn", rawAgentId, targetRole, false, "EXPERT_NOT_AUTHORIZED", reqId);
                return "EXPERT_NOT_AUTHORIZED";
            }
            // ③ 禁止 timeout_seconds=0（后台脱离请求生命周期的 fire-and-forget）与子 Agent 直接向用户暴露。
            Integer timeoutSec = intArg(args, "timeout_seconds");
            Boolean exposeToUser = boolArg(args, "expose_to_user");
            if ((timeoutSec != null && timeoutSec <= 0) || Boolean.TRUE.equals(exposeToUser)) {
                recordDelegation("agent_spawn", rawAgentId, targetRole, false, "ASYNC_DELEGATION_FORBIDDEN", reqId);
                return "ASYNC_DELEGATION_FORBIDDEN";
            }
            String label = stringArg(args, "label");
            // ④ 标签固定为专家 ID，避免追问经别名绕过角色检查。
            if (label != null && !label.isBlank() && !label.equals(agentIdFor(targetRole))) {
                recordDelegation("agent_spawn", rawAgentId, targetRole, false, "INVALID_EXPERT_LABEL", reqId);
                return "INVALID_EXPERT_LABEL";
            }
            // ⑤ T2_SINGLE_EXPERT 模式下最多只允许委托 1 个专业角色；若需追问同一专家应使用 agent_send。
            if (routePlan.mode() == ExecutionMode.T2_SINGLE_EXPERT && state != null
                    && !state.spawnedAgentIds().isEmpty()) {
                recordDelegation("agent_spawn", rawAgentId, targetRole, false, "T2_SINGLE_EXPERT_LIMIT_EXCEEDED", reqId);
                return "T2_SINGLE_EXPERT_LIMIT_EXCEEDED";
            }
            recordDelegation("agent_spawn", rawAgentId.trim().toLowerCase(Locale.ROOT), targetRole, true, null, reqId);
            return null;
        }

        if ("agent_send".equals(toolName)) {
            Integer timeoutSec = intArg(args, "timeout_seconds");
            if (timeoutSec != null && timeoutSec <= 0) {
                recordDelegation("agent_send", stringArg(args, "agent_key"), null, false, "ASYNC_DELEGATION_FORBIDDEN", reqId);
                return "ASYNC_DELEGATION_FORBIDDEN";
            }
            String agentKey = stringArg(args, "agent_key");
            String label = stringArg(args, "label");
            boolean hasKey = agentKey != null && !agentKey.isBlank();
            boolean hasLabel = label != null && !label.isBlank();
            // ⑥ 仅接受框架返回的 key 或本轮约定的角色标签，缺失时拒绝推断。
            String resolvedAgentId = hasKey == hasLabel ? null
                    : hasKey ? extractAgentIdFromKey(agentKey) : label;
            ExpertRole targetRole = resolveRole(resolvedAgentId);
            if (targetRole == null || !routePlan.allowsExpert(targetRole)) {
                recordDelegation("agent_send", resolvedAgentId, targetRole, false, "EXPERT_NOT_AUTHORIZED", reqId);
                return "EXPERT_NOT_AUTHORIZED";
            }
            if (state != null && !state.spawnedAgentIds().contains(resolvedAgentId)) {
                recordDelegation("agent_send", resolvedAgentId, targetRole, false, "UNSPAWNED_AGENT_SEND_FORBIDDEN", reqId);
                return "UNSPAWNED_AGENT_SEND_FORBIDDEN";
            }
            recordDelegation("agent_send", resolvedAgentId, targetRole, true, null, reqId);
            return null;
        }
        return null;
    }

    private void recordDelegation(String action, String agentId, ExpertRole role,
                                  boolean allowed, String denyCode, String reqId) {
        int planVer = routePlan == null ? 0 : routePlan.planVersion();
        ResultRegistry.DelegationRecord rec = registry != null
                ? registry.recordDelegation(action, agentId, role, planVer, allowed, denyCode)
                : new ResultRegistry.DelegationRecord("dlg-local", action, agentId == null ? "" : agentId,
                role, planVer, allowed, denyCode, System.currentTimeMillis());
        if (state != null) {
            state.recordDelegation(rec);
            if (allowed && state.context() != null) {
                state.context().emit("harness_delegated", Map.of(
                        "delegationId", rec.delegationId(),
                        "action", rec.action(),
                        "agentId", rec.agentId(),
                        "role", role == null ? "" : role.name(),
                        "planVersion", planVer));
            }
        }
        if (allowed) {
            log.info("harness.delegate action={} requestId={} planVersion={} mode={} agentId={} role={}",
                    action, reqId, planVer, routePlan == null ? null : routePlan.mode(),
                    agentId, role == null ? null : role.name());
        } else {
            log.warn("harness.delegate.denied action={} requestId={} planVersion={} agentId={} role={} code={}",
                    action, reqId, planVer, agentId, role == null ? null : role.name(), denyCode);
        }
    }

    String denyReason(String toolName) {
        // ① 叶子专家严禁再次发起子 Agent 委托（禁止递归委托）。
        if (toolName != null && DELEGATION_TOOLS.contains(toolName)) {
            return "RECURSIVE_DELEGATION_FORBIDDEN";
        }
        if (routePlan == null) {
            return "NO_ROUTE_PLAN";
        }
        // ② 核对专家角色与工具白名单以及写操作授权。
        if (activeRole != null && !routePlan.allowsExpert(activeRole)) {
            return "EXPERT_NOT_AUTHORIZED";
        }
        if (toolName == null || !routePlan.allowsTool(toolName)) {
            return "TOOL_NOT_WHITELISTED";
        }
        if (WRITE_TOOLS.contains(toolName) && !routePlan.writeAuthorized()) {
            return "WRITE_NOT_AUTHORIZED";
        }
        // ③ 核对请求取消状态与共享执行预算。
        if (state != null && !state.usable()) {
            return state.blockReason() == null ? "BUDGET_EXHAUSTED" : state.blockReason();
        }
        if (routePlan.budget() != null && !routePlan.budget().usable()) {
            return "BUDGET_EXHAUSTED";
        }
        return null;
    }

    private static String extractAgentIdFromKey(String agentKey) {
        if (agentKey == null || agentKey.isBlank()) {
            return null;
        }
        String trimmed = agentKey.trim();
        if (trimmed.startsWith("agent:")) {
            String[] parts = trimmed.split(":");
            if (parts.length >= 2 && !parts[1].isBlank()) {
                return parts[1].trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static String stringArg(Map<String, Object> args, String key) {
        Object val = args.get(key);
        return val == null ? null : String.valueOf(val).trim();
    }

    private static Integer intArg(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Boolean boolArg(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (val instanceof Boolean b) {
            return b;
        }
        if (val instanceof String s && !s.isBlank()) {
            return Boolean.parseBoolean(s.trim());
        }
        return null;
    }
}
