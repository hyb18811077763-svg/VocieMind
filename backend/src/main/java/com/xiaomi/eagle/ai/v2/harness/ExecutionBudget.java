package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全局共享执行预算（对应 V2.1 ExecutionBudget）：统一约束工具次数、模型次数、并发、委派深度与截止时间。
 */
public final class ExecutionBudget {

    private final AiRunContext runContext;
    private final int maxConcurrency;
    private final int maxDepth;
    /** 为证据补查与最终汇总保留的额度，避免专家把预算吃光后无法收口。 */
    private final int reservedToolCalls;
    private final int reservedModelCalls;
    private final AtomicInteger currentDepth = new AtomicInteger(0);

    public ExecutionBudget(AiRunContext runContext, int maxConcurrency, int maxDepth) {
        this(runContext, maxConcurrency, maxDepth, 0, 0);
    }

    public ExecutionBudget(AiRunContext runContext, int maxConcurrency, int maxDepth,
                           int reservedToolCalls, int reservedModelCalls) {
        this.runContext = runContext;
        this.maxConcurrency = Math.max(1, maxConcurrency);
        this.maxDepth = Math.max(1, maxDepth);
        this.reservedToolCalls = Math.max(0, reservedToolCalls);
        this.reservedModelCalls = Math.max(0, reservedModelCalls);
    }

    /** 同一执行上下文下调整保留额度（G2 规划使用）。 */
    public ExecutionBudget withReserve(int tools, int models) {
        return new ExecutionBudget(runContext, maxConcurrency, maxDepth, tools, models);
    }

    public int reservedToolCalls() {
        return reservedToolCalls;
    }

    public int reservedModelCalls() {
        return reservedModelCalls;
    }

    /** 剩余工具额度已触及保留线：只允许证据补查/finalize 继续。 */
    public boolean toolBudgetAtReserve() {
        return remainingToolCalls() <= reservedToolCalls;
    }

    /** 剩余模型额度已触及保留线：只允许最终汇总，不再新增专家。 */
    public boolean modelBudgetAtReserve() {
        return remainingModelCalls() <= reservedModelCalls;
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    public int maxDepth() {
        return maxDepth;
    }

    public boolean tryEnterDepth() {
        while (true) {
            int cur = currentDepth.get();
            if (cur >= maxDepth) {
                return false;
            }
            if (currentDepth.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    public void exitDepth() {
        currentDepth.updateAndGet(v -> Math.max(0, v - 1));
    }

    public long remainingMillis() {
        return runContext == null ? 0L : runContext.requestRemainingMillis();
    }

    public boolean usable() {
        return runContext != null && !runContext.cancelled() && remainingMillis() > 0;
    }

    public int remainingToolCalls() {
        return runContext == null ? 0 : Math.max(0, runContext.maxToolCalls() - runContext.toolCalls());
    }

    public int remainingModelCalls() {
        return runContext == null ? 0 : Math.max(0, runContext.maxModelCalls() - runContext.modelCalls());
    }
}
