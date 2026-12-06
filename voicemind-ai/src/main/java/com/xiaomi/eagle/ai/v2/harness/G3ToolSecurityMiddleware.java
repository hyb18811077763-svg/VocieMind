package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.spring.V2ToolSession;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * G3 工具安全网关：校验工具白名单、专家权限、写操作授权、注入服务端冻结范围、去重与预算扣减，
 * 并把每次可信产出自动注册进 {@link ResultRegistry}。
 */
@Slf4j
public class G3ToolSecurityMiddleware {

    private static final Set<String> WRITE_TOOLS = Set.of("save_on_demand_report", "register_monitor_task");

    private final RoutePlan routePlan;
    private final V2ToolSession session;
    private final ResultRegistry registry;
    private final ObjectMapper objectMapper;

    public G3ToolSecurityMiddleware(RoutePlan routePlan,
                                    V2ToolSession session,
                                    ResultRegistry registry,
                                    ObjectMapper objectMapper) {
        this.routePlan = routePlan;
        this.session = session;
        this.registry = registry;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    /**
     * 委派给自带 {@link V2ToolSession#execute} 的 L6 工具（避免重复扣减 toolCalls 预算与重复 SSE 事件）。
     */
    public String invokeDelegate(ExpertRole role, String toolName, Supplier<String> delegateCall) {
        String denial = authorize(role, toolName);
        if (denial != null) {
            return denial;
        }
        String rawJson = delegateCall.get();
        recordRegistryIfValid(role, toolName, rawJson);
        return rawJson;
    }

    /**
     * 直接执行非 V2L6Toolbox 的受控工具（如 ActionAgent 写报告工具），由本网关负责调用 {@link V2ToolSession#execute}。
     */
    public String invoke(ExpertRole role, String toolName, String dataView,
                         Map<String, Object> args, Supplier<Map<String, Object>> action) {
        String denial = authorize(role, toolName);
        if (denial != null) {
            return denial;
        }
        Map<String, Object> enforcedArgs = new LinkedHashMap<>(args == null ? Map.of() : args);
        enforcedArgs.put("_pinnedFingerprint", routePlan.pinnedRoute().fingerprint());

        String rawJson = session.execute(toolName, dataView, enforcedArgs, action);
        recordRegistryIfValid(role, toolName, rawJson);
        return rawJson;
    }

    private String authorize(ExpertRole role, String toolName) {
        if (role != null && !routePlan.allowsExpert(role)) {
            return deny("EXPERT_NOT_AUTHORIZED", "当前执行计划未授权专家角色：" + role.name());
        }
        if (!routePlan.allowsTool(toolName)) {
            return deny("TOOL_NOT_WHITELISTED", "工具不在 G2 白名单内：" + toolName);
        }
        if (WRITE_TOOLS.contains(toolName) && !routePlan.writeAuthorized()) {
            return deny("WRITE_NOT_AUTHORIZED", "写操作未获 G2 写权限授权：" + toolName);
        }
        AiRunContext ctx = session.context();
        if (ctx != null && ctx.cancelled()) {
            return deny("CANCELLED", "请求已取消");
        }
        if (!routePlan.budget().usable()) {
            return deny("BUDGET_EXHAUSTED", "执行预算已耗尽或超时");
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private void recordRegistryIfValid(ExpertRole role, String toolName, String rawJson) {
        if (registry == null || rawJson == null || rawJson.isBlank()) {
            return;
        }
        try {
            Map<String, Object> out = objectMapper.readValue(rawJson, Map.class);
            if (out != null && out.get("error") == null) {
                AiExecutionState state = session.state();
                String resultVersion = out.get("resultVersion") == null
                        ? null : String.valueOf(out.get("resultVersion"));
                List<String> evIds = out.get("evidenceIds") instanceof List<?> raw
                        ? raw.stream().map(String::valueOf).toList() : List.of();
                registry.register(role, toolName, "G3 verified tool output",
                        state.trustedMetrics(), evIds, resultVersion);
            }
        } catch (Exception ignored) {
            // 非 JSON 输出不阻断主流程
        }
    }

    public boolean finalizeDraft(Map<String, Object> draft) {
        return session.finalizeDraft(draft);
    }

    public V2ToolSession session() {
        return session;
    }

    public RoutePlan routePlan() {
        return routePlan;
    }

    private String deny(String code, String message) {
        log.warn("ai.v2.g3 denied code={} msg={}", code, message);
        if (session.context() != null) {
            session.context().recordTool("g3_gate", Map.of("code", code), false, code);
        }
        try {
            return objectMapper.writeValueAsString(Map.of("error", code, "message", message));
        } catch (Exception e) {
            return "{\"error\":\"" + code + "\"}";
        }
    }
}
