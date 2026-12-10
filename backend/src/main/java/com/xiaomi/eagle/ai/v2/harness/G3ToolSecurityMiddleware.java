package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDatasetScope;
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
 * G3 业务工具安全网关：
 * <ul>
 *   <li>在真正执行业务查询或写操作前校验专家角色、工具白名单、写授权、取消状态与共享预算；</li>
 *   <li>跨线程传播服务端冻结的 {@code datasetKey}，避免 Reactor 子线程丢失 ThreadLocal 范围；</li>
 *   <li>将权威结果登记至请求级 {@link ResultRegistry} 并注入 {@code _findingId} 引用，同时输出独立的专家工具审计日志。</li>
 * </ul>
 */
@Slf4j
public class G3ToolSecurityMiddleware {

    private static final Set<String> ESSENTIAL_TOOLS = Set.of(
            "get_negative_reasons", "search_reviews", "review_detail", "finalize_answer",
            "save_on_demand_report");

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
     * 委派给自带 {@link V2ToolSession#execute} 的 L6 工具，避免重复扣减 toolCalls 预算与重复发射 SSE 事件。
     */
    public String invokeDelegate(ExpertRole role, String toolName, Supplier<String> delegateCall) {
        // ① 执行前核对专家身份、G2 工具白名单、请求取消状态与共享预算。
        String denial = authorize(role, toolName);
        if (denial != null) {
            return denial;
        }
        // ② 在子线程显式绑定 G2 冻结的数据集范围，防止原生子 Agent 异步切换线程后丢失上下文。
        String datasetKey = routePlan.pinnedRoute() == null ? null : routePlan.pinnedRoute().datasetKey();
        String rawJson = datasetKey == null
                ? delegateCall.get()
                : AiDatasetScope.withDataset(datasetKey, delegateCall::get);
        // ③ 将可信统计/证据登记到 ResultRegistry，向专家返回带 _findingId 的事实引用。
        return recordRegistryIfValid(role, toolName, rawJson);
    }

    /**
     * 直接执行受控工具（如 ActionAgent 写报告），由本网关注入冻结范围指纹并调用 {@link V2ToolSession#execute}。
     */
    public String invoke(ExpertRole role, String toolName, String dataView,
                         Map<String, Object> args, Supplier<Map<String, Object>> action) {
        String denial = authorize(role, toolName);
        if (denial != null) {
            return denial;
        }
        Map<String, Object> enforcedArgs = new LinkedHashMap<>(args == null ? Map.of() : args);
        enforcedArgs.put("_pinnedFingerprint", routePlan.pinnedRoute().fingerprint());
        enforcedArgs.put("_planVersion", routePlan.planVersion());

        String datasetKey = routePlan.pinnedRoute() == null ? null : routePlan.pinnedRoute().datasetKey();
        String rawJson = datasetKey == null
                ? session.execute(toolName, dataView, enforcedArgs, action)
                : AiDatasetScope.withDataset(datasetKey, () -> session.execute(toolName, dataView, enforcedArgs, action));
        return recordRegistryIfValid(role, toolName, rawJson);
    }

    /** ① Java 在 G4 验收后提交已冻结的报告，沿用原请求预算并重新过 G3。 */
    <T> T commitReport(String idempotencyKey, Supplier<T> write) {
        String tool = "save_on_demand_report";
        String denial = authorize(ExpertRole.ACTION_AGENT, tool);
        if (denial != null) {
            throw new IllegalStateException(denial);
        }
        var state = session.state();
        var context = session.context();
        String view = "report:write";
        if (!state.tryStartTool(tool, view)) {
            String reason = state.blockReason();
            throw new IllegalStateException(reason == null ? "TOOL_BUDGET_EXHAUSTED" : reason);
        }
        Map<String, Object> args = Map.of("idempotencyKey", idempotencyKey);
        boolean ok = false;
        try {
            T result = write.get();
            ok = result != null;
            return result;
        } finally {
            String reason = ok ? null : "REPORT_SAVE_FAILED";
            state.recordTool(tool, ok, reason, view);
            context.recordTool(tool, args, ok, reason);
        }
    }

    private String authorize(ExpertRole role, String toolName) {
        if (role != null && !routePlan.allowsExpert(role)) {
            return deny("EXPERT_NOT_AUTHORIZED", "当前执行计划未授权专家角色：" + role.name());
        }
        if (!routePlan.allowsTool(toolName)) {
            return deny("TOOL_NOT_WHITELISTED", "工具不在 G2 白名单内：" + toolName);
        }
        // ② 预算临界：非证据/收口类工具不得再挤占保留额度，保证最终汇总与证据引用仍可完成。
        if (!ESSENTIAL_TOOLS.contains(toolName) && routePlan.budget().toolBudgetAtReserve()) {
            return deny("TOOL_BUDGET_RESERVED", "剩余工具额度仅保留给证据补查与最终汇总：" + toolName);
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
    private String recordRegistryIfValid(ExpertRole role, String toolName, String rawJson) {
        if (registry == null || rawJson == null || rawJson.isBlank()) {
            return rawJson;
        }
        try {
            Map<String, Object> out = objectMapper.readValue(rawJson, LinkedHashMap.class);
            if (out != null && out.get("error") == null) {
                AiExecutionState state = session.state();
                String resultVersion = out.get("resultVersion") == null
                        ? null : String.valueOf(out.get("resultVersion"));
                List<String> evIds = out.get("evidenceIds") instanceof List<?> raw
                        ? raw.stream().map(String::valueOf).toList() : List.of();
                ResultRegistry.Finding finding = registry.register(role, toolName, "G3 verified tool output",
                        state.trustedMetrics(), evIds, resultVersion);
                String reqId = session.context() == null ? "unknown" : session.context().requestId();
                log.info("harness.specialist.tool requestId={} planVersion={} expert={} tool={} findingId={} resultVersion={}",
                        reqId, routePlan.planVersion(), role == null ? "NONE" : role.name(),
                        toolName, finding.findingId(), resultVersion);
                out.put("_findingId", finding.findingId());
                out.put("_planVersion", routePlan.planVersion());
                return objectMapper.writeValueAsString(out);
            }
        } catch (Exception ignored) {
            // 非 JSON 输出原样透传
        }
        return rawJson;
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
        String reqId = session.context() == null ? "unknown" : session.context().requestId();
        log.warn("harness.specialist.denied requestId={} planVersion={} code={} msg={}",
                reqId, routePlan == null ? null : routePlan.planVersion(), code, message);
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
