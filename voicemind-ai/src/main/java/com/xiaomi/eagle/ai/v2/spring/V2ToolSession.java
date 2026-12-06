package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * G3 工具会话：所有 7 个 L6 工具的唯一执行入口。
 *
 * <p>职责：
 * <ul>
 *   <li>执行前检查取消、请求 deadline、finalize 状态；</li>
 *   <li>向 {@link AiExecutionState#tryStartTool} 原子预占工具预算；</li>
 *   <li>支持请求内同参数工具结果复用（仍计工具预算，不重复查询 ES）；</li>
 *   <li>发送真实 SSE {@code tool_started / tool_finished} 事件；</li>
 *   <li>任何业务异常转为结构化 JSON 错误返回给 ReActAgent，防止死循环重试。</li>
 * </ul>
 */
@Slf4j
public class V2ToolSession {

    private final AiV2Models.PinnedRoute route;
    private final AiRunContext context;
    private final AiExecutionState state;
    private final ObjectMapper objectMapper;

    public V2ToolSession(AiV2Models.PinnedRoute route, AiRunContext context,
                         AiExecutionState state, ObjectMapper objectMapper) {
        this.route = route;
        this.context = context;
        this.state = state;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    public AiV2Models.PinnedRoute route() {
        return route;
    }

    public AiRunContext context() {
        return context;
    }

    public AiExecutionState state() {
        return state;
    }

    public String execute(String toolName, String dataView, Map<String, Object> args,
                          Supplier<Map<String, Object>> supplier) {
        long started = System.currentTimeMillis();
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        if (context != null && context.cancelled()) {
            return error("CANCELLED", "本次请求已取消");
        }
        if (state.finalizedDraft() != null) {
            return error("ANSWER_FINALIZED", "结论已提交，不能再继续调用工具");
        }
        if (!state.tryStartTool(toolName, dataView)) {
            String reason = state.blockReason() != null ? state.blockReason() : "TOOL_BUDGET_EXHAUSTED";
            emitFinished(toolName, false, started, reason);
            if (context != null) {
                context.recordTool(toolName, safeArgs, false, reason);
            }
            return error(reason, "工具预算耗尽或请求已超时/取消，请使用已有数据收尾");
        }

        emitStarted(toolName, safeArgs);

        String cacheKey = toolName + "|" + dataView + "|" + safeArgs;
        Map<String, Object> cached = state.cachedToolResult(cacheKey);
        if (cached != null) {
            state.recordTool(toolName, true, "CACHED", dataView);
            if (context != null) {
                context.recordTool(toolName, safeArgs, true, "CACHED");
            }
            emitFinished(toolName, true, started, "CACHED");
            return toJson(cached);
        }

        try {
            Map<String, Object> result = supplier.get();
            if (result == null) {
                result = Map.of("ok", false);
            }
            String errorCode = result.get("error") instanceof String s ? s : null;
            boolean ok = errorCode == null;
            if (ok) {
                state.cacheToolResult(cacheKey, result);
            }
            state.recordTool(toolName, ok, errorCode, dataView);
            if (context != null) {
                context.recordTool(toolName, safeArgs, ok, errorCode);
            }
            emitFinished(toolName, ok, started, errorCode);
            return toJson(result);
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("ai.v2.g3 tool failed tool={} type={} msg={}", toolName,
                    e.getClass().getSimpleName(), msg);
            state.recordTool(toolName, false, "TOOL_FAILED", dataView);
            if (context != null) {
                context.recordTool(toolName, safeArgs, false, "TOOL_FAILED");
            }
            emitFinished(toolName, false, started, "TOOL_FAILED");
            return error("TOOL_FAILED", msg);
        }
    }

    public boolean finalizeDraft(Map<String, Object> draft) {
        boolean accepted = state.finalizeOnce(draft);
        if (context != null) {
            context.emit("tool_finished", Map.of(
                    "toolName", "finalize_answer",
                    "ok", accepted,
                    "elapsedMs", 0L));
        }
        return accepted;
    }

    private void emitStarted(String toolName, Map<String, Object> args) {
        if (context != null) {
            context.emit("tool_started", Map.of(
                    "toolName", toolName,
                    "arguments", args));
        }
    }

    private void emitFinished(String toolName, boolean ok, long started, String reason) {
        if (context != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("toolName", toolName);
            payload.put("ok", ok);
            payload.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - started));
            if (reason != null) {
                payload.put("reason", reason);
            }
            context.emit("tool_finished", payload);
        }
    }

    private String error(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", code);
        out.put("message", message);
        return toJson(out);
    }

    private String toJson(Map<String, Object> data) {
        try {
            return objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            return "{\"error\":\"SERIALIZE_FAILED\"}";
        }
    }
}
