package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * G3 执行状态：工具尝试、结果、条件判定、预算预占、deadline、取消的统一视图。
 *
 * <p>预算不在各处各算一遍：{@link #tryStartTool} 直接向 {@link AiRunContext} 原子预占，
 * 取消/超时/次数耗尽都在同一把锁下判定，模型无法通过并行调用或重试绕过上限。
 *
 * <p>取消后不再发起新工具调用，但已发生的调用必须如实记账（attempts 不因取消而清零）。
 */
public final class AiExecutionState {

    private final AiRunContext context;
    private final int maxToolCalls;
    private final int maxModelCalls;
    private final AtomicInteger modelStarts = new AtomicInteger();
    private final List<AiV2Models.ToolAttempt> attempts = Collections.synchronizedList(new ArrayList<>());
    private final List<AiV2Models.ConditionalOutcome> conditionals =
            Collections.synchronizedList(new ArrayList<>());

    public AiExecutionState(AiRunContext context) {
        this.context = context;
        this.maxToolCalls = context == null ? 0 : context.maxToolCalls();
        this.maxModelCalls = context == null ? 0 : context.maxModelCalls();
    }

    public AiRunContext context() {
        return context;
    }

    public boolean cancelled() {
        return context != null && context.cancelled();
    }

    public boolean usable() {
        return context != null && !context.cancelled() && context.requestRemainingMillis() > 0;
    }

    /** 被拒绝的原因码：取消、超时、工具/模型次数上限。 */
    public String blockReason() {
        if (context == null) {
            return "NO_CONTEXT";
        }
        if (context.cancelled()) {
            return "CANCELLED";
        }
        if (context.requestRemainingMillis() <= 0) {
            return "DEADLINE_EXCEEDED";
        }
        return null;
    }

    /**
     * 原子预占一次工具调用。返回 false 时调用方不得真正执行工具；
     * 被拒绝的尝试同样记入 attempts，避免「预算耗尽」看起来像没发生。
     */
    public synchronized boolean tryStartTool(String tool, String dataView) {
        String blocked = blockReason();
        if (blocked != null) {
            attempts.add(new AiV2Models.ToolAttempt(tool, false, blocked, dataView, System.currentTimeMillis()));
            return false;
        }
        if (!context.tryStartToolCall()) {
            attempts.add(new AiV2Models.ToolAttempt(tool, false, "TOOL_BUDGET_EXHAUSTED", dataView,
                    System.currentTimeMillis()));
            return false;
        }
        return true;
    }

    public void recordTool(String tool, boolean ok, String errorCode, String dataView) {
        attempts.add(new AiV2Models.ToolAttempt(tool, ok, errorCode, dataView, System.currentTimeMillis()));
    }

    /** 模型调用预占：与工具共用同一份请求预算，取消/超时后不再发起。 */
    public synchronized boolean tryStartModel() {
        String blocked = blockReason();
        if (blocked != null) {
            return false;
        }
        if (!context.tryStartModelCall()) {
            return false;
        }
        modelStarts.incrementAndGet();
        return true;
    }

    public void addConditional(AiV2Models.ConditionalOutcome outcome) {
        if (outcome != null) {
            conditionals.add(outcome);
        }
    }

    public List<AiV2Models.ToolAttempt> attempts() {
        synchronized (attempts) {
            return List.copyOf(attempts);
        }
    }

    public List<AiV2Models.ConditionalOutcome> conditionals() {
        synchronized (conditionals) {
            return List.copyOf(conditionals);
        }
    }

    public int toolStarts() {
        return context == null ? 0 : context.toolCalls();
    }

    public int modelStarts() {
        return context == null ? 0 : context.modelCalls();
    }

    public int maxToolCalls() {
        return maxToolCalls;
    }

    public int maxModelCalls() {
        return maxModelCalls;
    }

    public long remainingMillis() {
        return context == null ? 0 : context.requestRemainingMillis();
    }

    /** 对外快照：终态落库只认这里，不用调用方猜计数。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("modelCalls", modelStarts());
        map.put("toolCalls", toolStarts());
        map.put("attempts", attempts());
        map.put("conditionals", conditionals());
        map.put("remainingMs", remainingMillis());
        map.put("cancelled", cancelled());
        map.put("blockReason", blockReason());
        return map;
    }
}
