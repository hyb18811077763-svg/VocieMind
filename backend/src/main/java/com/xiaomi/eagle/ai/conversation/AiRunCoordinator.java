package com.xiaomi.eagle.ai.conversation;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.prompt.AiConfigProvider;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 单次请求协调器：唯一并发门控 + AI/规则二选一。
 *
 * <p>为什么需要它：每个入口各自 new 上下文时，模型次数、截止时间、并发上限都会各算各的；
 * Agent 失败后再走 rule 又可能顺手再请求一次模型，造成二次计费。这里保证：
 * <ul>
 *   <li>一次 HTTP 请求最多拿一次名额（公平信号量 4 + 最多 16 个等待者）；</li>
 *   <li>AI 分支抛错时只执行一次纯规则分支，规则分支内部不再请求模型；</li>
 *   <li>用户取消 / 删除会话不降级，直接结束，避免"取消后还在后台花钱"。</li>
 * </ul>
 */
@Slf4j
@Component
public class AiRunCoordinator {

    /** 排队失败时抛给 controller 的受控异常，按「AI 暂不可用」处理而不是 500。 */
    public static class RejectedException extends RuntimeException {
        public RejectedException(String message) {
            super(message);
        }
    }

    /** 用户主动取消：调用方应结束为 CANCELLED，不执行规则兜底。 */
    public static class CancelledException extends RuntimeException {
        public CancelledException(String message) {
            super(message);
        }
    }

    private final Semaphore permits;
    private final AtomicInteger waiting = new AtomicInteger();
    private final int maxWaiting;
    private final long waitMs;
    private final long modelBudgetMs;
    private final long requestBudgetMs;
    private final int maxToolCalls;
    private final int maxModelCalls;
    /** 配置快照来源；为 null 时退回构造参数（单测/脚本）。 */
    private final AiConfigProvider configProvider;

    @org.springframework.beans.factory.annotation.Autowired
    public AiRunCoordinator(AiProperties properties, AiConfigProvider configProvider) {
        this(properties.getConcurrency(), properties.getQueueCapacity(),
                properties.getQueueWaitMs(), properties.getModelBudgetMs(),
                properties.getRequestTimeoutMs(), properties.getMaxToolCalls(),
                properties.getMaxModelCalls(), configProvider);
    }

    /** 兼容旧单测：没有配置来源时预算/次数只来自构造参数。 */
    public AiRunCoordinator(int concurrency, int queueCapacity, long waitMs,
                            long modelBudgetMs, long requestBudgetMs,
                            int maxToolCalls, int maxModelCalls) {
        this(concurrency, queueCapacity, waitMs, modelBudgetMs, requestBudgetMs,
                maxToolCalls, maxModelCalls, null);
    }

    public AiRunCoordinator(int concurrency, int queueCapacity, long waitMs,
                            long modelBudgetMs, long requestBudgetMs,
                            int maxToolCalls, int maxModelCalls,
                            AiConfigProvider configProvider) {
        this.configProvider = configProvider;
        this.permits = new Semaphore(Math.max(1, concurrency), true);
        this.maxWaiting = Math.max(0, queueCapacity);
        this.waitMs = Math.max(1L, waitMs);
        this.modelBudgetMs = Math.max(1000L, modelBudgetMs);
        this.requestBudgetMs = Math.max(modelBudgetMs + 1000L, requestBudgetMs);
        this.maxToolCalls = Math.max(0, maxToolCalls);
        this.maxModelCalls = Math.max(1, maxModelCalls);
    }

    /** 新建一次请求上下文：到达时间在 HTTP 入口就取，不从 worker 启动才计时。 */
    public AiRunContext newContext(String requestId, String ownerId, String sessionId,
                                   long arrivedAtMillis, java.util.function.Consumer<java.util.Map<String, Object>> sink) {
        // 只在这里取一次快照：并发/队列等结构参数仍用本地启动配置，请求参数用快照。
        AiConfigSnapshot snapshot = configProvider == null ? null : configProvider.current();
        AiRuntimeSettings runtime = snapshot == null ? null : snapshot.runtimeSettings();
        long modelBudget = runtime == null ? modelBudgetMs : runtime.modelBudgetMs();
        long requestBudget = runtime == null ? requestBudgetMs : runtime.requestTimeoutMs();
        int tools = runtime == null ? maxToolCalls : runtime.maxToolCalls();
        int models = runtime == null ? maxModelCalls : runtime.maxModelCalls();
        return new AiRunContext(requestId, ownerId, sessionId, arrivedAtMillis,
                modelBudget, requestBudget, tools, models, sink, snapshot);
    }

    /**
     * 在唯一门控下执行一次 AI 请求。
     *
     * @param context  已创建的请求上下文（含截止时间与取消标记）
     * @param aiWork   模型分支；抛任何异常都只降级一次
     * @param ruleWork 纯规则分支；不得再请求模型
     */
    public <T> T execute(AiRunContext context,
                         Function<AiRunContext, T> aiWork,
                         Function<AiRunContext, T> ruleWork) {
        if (context.cancelled()) {
            throw new CancelledException("已取消");
        }
        boolean acquired = acquire(context);
        if (!acquired) {
            // 排队超时：用剩余 HTTP 预算做纯规则兜底，不无限排队也不丢请求。
            log.warn("ai.gate rejected requestId={} reason=QUEUE_TIMEOUT", context.requestId());
            return ruleWork.apply(context);
        }
        try {
            if (context.cancelled()) {
                throw new CancelledException("已取消");
            }
            try {
                T result = aiWork.apply(context);
                if (context.cancelled()) {
                    // 取消发生在模型返回前：结果作废，不能写成功，也不能再跑规则兜底。
                    throw new CancelledException("已取消");
                }
                if (result != null) {
                    return result;
                }
            } catch (CancelledException e) {
                throw e;
            } catch (RuntimeException e) {
                if (context.cancelled()) {
                    throw new CancelledException("已取消");
                }
                log.warn("ai.gate degrade requestId={} type={}", context.requestId(),
                        e.getClass().getSimpleName());
            }
            if (context.cancelled()) {
                throw new CancelledException("已取消");
            }
            return ruleWork.apply(context);
        } finally {
            permits.release();
        }
    }

    /** 公平排队：超过等待上限或等待超时都立即返回 false，由调用方决定兜底。 */
    private boolean acquire(AiRunContext context) {
        if (permits.tryAcquire()) {
            return true;
        }
        if (waiting.get() >= maxWaiting) {
            return false;
        }
        waiting.incrementAndGet();
        try {
            long budget = Math.min(waitMs, Math.max(0, context.requestRemainingMillis()));
            if (budget <= 0) {
                return false;
            }
            return permits.tryAcquire(budget, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            waiting.decrementAndGet();
        }
    }

    /** 供测试观测。 */
    public int availablePermits() {
        return permits.availablePermits();
    }

    public int waiting() {
        return waiting.get();
    }
}
