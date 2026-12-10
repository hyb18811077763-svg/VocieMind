package com.xiaomi.eagle.ai.agentscope;

import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 一次 AI 请求的独立执行上下文：预算、取消、工具计数、用量与本轮证据。
 *
 * <p>每次 HTTP 请求 new 一个，绝不跨请求共享；同一请求里的报告多张卡片也必须共用同一个实例，
 * 否则每张卡都会重新计一次截止时间，等于把 20 秒预算无限续期。
 *
 * <p>时间用 {@link System#nanoTime()} 只算耗时，避免系统时钟回拨导致预算变负；
 * 记录给前端的秒级时间仍用毫秒时间戳。
 */
public class AiRunContext {

    private final String requestId;
    private final String ownerId;
    private final String sessionId;
    private final long arrivedAtMillis;
    private final long arrivedNanos;
    private final long modelDeadlineNanos;
    private final long requestDeadlineNanos;
    private final int maxToolCalls;
    private final int maxModelCalls;
    private final EvidenceBundle evidence = new EvidenceBundle();
    private final Consumer<Map<String, Object>> eventSink;
    /** 本请求固定的配置快照；null 只出现在旧测试/兼容构造里。 */
    private final AiConfigSnapshot config;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    /** 终态事件（cancelled）去重标记：同一请求只允许推送一次。 */
    private final AtomicBoolean terminalEmitted = new AtomicBoolean(false);
    private final AtomicInteger toolCalls = new AtomicInteger(0);
    private final AtomicInteger modelCalls = new AtomicInteger(0);
    private final AtomicInteger seq = new AtomicInteger(0);
    private final AtomicInteger inputTokens = new AtomicInteger(0);
    private final AtomicInteger outputTokens = new AtomicInteger(0);
    private final AtomicInteger usageMissing = new AtomicInteger(0);
    private final List<Map<String, Object>> toolTrace = new CopyOnWriteArrayList<>();
    private final List<AutoCloseable> cancelHooks = new CopyOnWriteArrayList<>();
    /** G2 授权后冻结的数据集，工具异步执行也必须按这一范围取数。 */
    private volatile java.time.LocalDate scopeFrom;
    private volatile java.time.LocalDate scopeTo;
    public java.time.LocalDate scopeFrom() { return scopeFrom; }
    public java.time.LocalDate scopeTo() { return scopeTo; }
    /** 页面已确认的日期必须传给异步工具，不能由模型退回成最后一天。 */
    public synchronized void pinWindow(java.time.LocalDate from, java.time.LocalDate to) {
        if (scopeFrom != null && (!scopeFrom.equals(from) || !scopeTo.equals(to)))
            throw new IllegalStateException("本次问答的日期已经冻结，不能中途切换");
        scopeFrom=from;scopeTo=to;
    }
    private volatile String datasetKey;
    public String datasetKey() { return datasetKey; }
    public synchronized void pinDatasetKey(String key) {
        if (datasetKey != null && !datasetKey.equals(key))
            throw new IllegalStateException("本次问答的数据集已经冻结，不能中途切换");
        datasetKey = key;
    }

    private volatile String cancelReason;
    /** 执行租约校验：多副本下失去租约后必须停止后续工具/模型/终态写入；默认始终有效（单测）。 */
    private volatile BooleanSupplier leaseValidator = () -> true;
    /** 本次请求是否真的调用过模型；纯规则入口保持 false。 */
    private final AtomicBoolean modelTouched = new AtomicBoolean(false);

    public AiRunContext(String requestId, String ownerId, String sessionId,
                        long arrivedAtMillis, long modelBudgetMs,
                        int maxToolCalls, int maxModelCalls,
                        Consumer<Map<String, Object>> eventSink) {
        this(requestId, ownerId, sessionId, arrivedAtMillis, modelBudgetMs,
                modelBudgetMs + 5000L, maxToolCalls, maxModelCalls, eventSink);
    }

    public AiRunContext(String requestId, String ownerId, String sessionId,
                        long arrivedAtMillis, long modelBudgetMs, long requestBudgetMs,
                        int maxToolCalls, int maxModelCalls,
                        Consumer<Map<String, Object>> eventSink) {
        this(requestId, ownerId, sessionId, arrivedAtMillis, modelBudgetMs, requestBudgetMs,
                maxToolCalls, maxModelCalls, eventSink, null);
    }

    /**
     * 带配置快照的构造：模型参数、历史长度、开关都从快照读，不再回读可变 AiProperties。
     * 预算/次数仍按传入值固定，避免深层代码再取一次全局值。
     */
    public AiRunContext(String requestId, String ownerId, String sessionId,
                        long arrivedAtMillis, long modelBudgetMs, long requestBudgetMs,
                        int maxToolCalls, int maxModelCalls,
                        Consumer<Map<String, Object>> eventSink,
                        AiConfigSnapshot config) {
        this.requestId = requestId;
        this.ownerId = ownerId;
        this.sessionId = sessionId;
        this.arrivedAtMillis = arrivedAtMillis;
        this.arrivedNanos = System.nanoTime();
        // 不设 1 秒下限：测试需要缩短预算，生产默认 20000ms 本身远大于下限。
        long model = Math.max(1L, modelBudgetMs);
        this.modelDeadlineNanos = arrivedNanos + model * 1_000_000L;
        this.requestDeadlineNanos = arrivedNanos + Math.max(model + 1000L,
                Math.max(1L, requestBudgetMs)) * 1_000_000L;
        this.maxToolCalls = Math.max(0, maxToolCalls);
        this.maxModelCalls = Math.max(1, maxModelCalls);
        this.eventSink = eventSink;
        this.config = config;
    }

    /** 绑定执行租约校验器（生产由 AiRequestExecutor 注入）。 */
    public void leaseValidator(BooleanSupplier validator) {
        this.leaseValidator = validator == null ? () -> true : validator;
    }

    /** 当前执行者是否仍持有租约；异常按失效处理，避免误继续写。 */
    public boolean leaseValid() {
        try {
            return leaseValidator.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 本请求固定的配置快照；旧测试构造时可能为 null。 */
    public AiConfigSnapshot config() {
        return config;
    }

    /** 快照里的运行参数；没有快照时返回 null，由调用方决定如何兜底。 */
    public AiRuntimeSettings runtime() {
        return config == null ? null : config.runtimeSettings();
    }

    public String requestId() {
        return requestId;
    }

    public String ownerId() {
        return ownerId;
    }

    public String sessionId() {
        return sessionId;
    }

    public long startedAtMillis() {
        return arrivedAtMillis;
    }

    public long deadlineMillis() {
        return arrivedAtMillis + modelRemainingMillis();
    }

    public EvidenceBundle evidence() {
        return evidence;
    }

    public boolean cancelled() {
        return cancelled.get();
    }

    public String cancelReason() {
        return cancelReason;
    }

    /**
     * 第一次取消返回 true 并执行已注册的清理回调；重复取消幂等返回 false。
     * 回调里只允许做「停止资源」这类快速动作，不做业务计算。
     */
    public boolean cancel(String reason) {
        if (!cancelled.compareAndSet(false, true)) {
            return false;
        }
        this.cancelReason = reason;
        for (AutoCloseable hook : cancelHooks) {
            try {
                hook.close();
            } catch (Exception ignored) {
                // 取消回调失败不阻断其他资源释放
            }
        }
        cancelHooks.clear();
        return true;
    }

    /** 兼容旧调用：没有原因时记 CLIENT_CANCELLED。 */
    public void cancel() {
        cancel("CLIENT_CANCELLED");
    }

    /**
     * 注册取消回调（例如 SDK 订阅 dispose、Future.cancel）。
     * 若上下文已取消，回调立即执行，避免注册与取消之间的竞态漏掉资源。
     */
    public AutoCloseable onCancel(Runnable callback) {
        if (callback == null) {
            return () -> {
            };
        }
        Runnable wrapped = () -> {
            try {
                callback.run();
            } catch (RuntimeException ignored) {
                // 单个资源取消失败不影响其他资源
            }
        };
        if (cancelled.get()) {
            wrapped.run();
            return () -> {
            };
        }
        AutoCloseable hook = wrapped::run;
        cancelHooks.add(hook);
        if (cancelled.get() && cancelHooks.remove(hook)) {
            wrapped.run();
        }
        return () -> cancelHooks.remove(hook);
    }

    /** 剩余模型预算；耗尽是 0，不是负数，调用方可直接拿去做超时判断。 */
    public long modelRemainingMillis() {
        return Math.max(0L, (modelDeadlineNanos - System.nanoTime()) / 1_000_000L);
    }

    public long requestRemainingMillis() {
        return Math.max(0L, (requestDeadlineNanos - System.nanoTime()) / 1_000_000L);
    }

    /** 旧名保留：语义等同模型截止时间。 */
    public long remainingMillis() {
        return modelRemainingMillis();
    }

    public boolean expired() {
        return cancelled.get() || modelRemainingMillis() <= 0 || requestRemainingMillis() <= 0;
    }

    /**
     * 原子尝试开始一次模型调用：先检查取消与剩余预算，再占用一次名额。
     * 返回 false 时调用方不得发出 SDK HTTP 请求；失败/异常调用同样占用名额。
     */
    public synchronized boolean tryStartModelCall() {
        if (cancelled.get() || modelRemainingMillis() <= 0 || requestRemainingMillis() <= 0) {
            return false;
        }
        if (modelCalls.get() >= maxModelCalls) {
            return false;
        }
        modelCalls.incrementAndGet();
        modelTouched.set(true);
        return true;
    }

    /** 旧调用点保留：只计数不拦；新代码必须用 tryStartModelCall。 */
    public int nextModelCall() {
        return modelCalls.incrementAndGet();
    }

    public int modelCalls() {
        return modelCalls.get();
    }

    public int maxModelCalls() {
        return maxModelCalls;
    }

    public boolean modelTouched() {
        return modelTouched.get();
    }

    /**
     * 原子尝试开始一次工具调用：参数错误、业务失败也占用名额，
     * 防止模型靠重试或并行批量调用绕过 3 次上限。
     */
    public synchronized boolean tryStartToolCall() {
        if (cancelled.get() || requestRemainingMillis() <= 0) {
            return false;
        }
        if (toolCalls.get() >= maxToolCalls) {
            return false;
        }
        toolCalls.incrementAndGet();
        return true;
    }

    public int nextToolCall() {
        return toolCalls.incrementAndGet();
    }

    public int toolCalls() {
        return toolCalls.get();
    }

    public int maxToolCalls() {
        return maxToolCalls;
    }

    /** 记录一次工具轨迹（成功或失败都记，含参数与错误类型）。 */
    public void recordTool(String name, Map<String, Object> arguments, boolean ok, String errorType) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("arguments", arguments == null ? Map.of() : arguments);
        row.put("ok", ok);
        if (errorType != null) {
            row.put("error", errorType);
        }
        row.put("atMillis", System.currentTimeMillis());
        toolTrace.add(row);
    }

    public List<Map<String, Object>> toolTrace() {
        return List.copyOf(toolTrace);
    }

    /** 累计 token 用量；供应商未返回时调用 missing，不伪造 0。 */
    public void addUsage(Integer input, Integer output) {
        if (input == null && output == null) {
            usageMissing.incrementAndGet();
            return;
        }
        if (input != null) {
            inputTokens.addAndGet(input);
        }
        if (output != null) {
            outputTokens.addAndGet(output);
        }
    }

    /** 发一条过程事件；SSE 未接时是空实现，不影响同步接口。 */
    /**
     * 终态事件只发一次：取消既可能由取消接口主动推、也可能由 worker 收尾推，
     * 前端不该看到两条 cancelled。调用方各自触发也只会有一条真正发出去。
     */
    public boolean emitTerminal(String event, Map<String, Object> payload) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return false;
        }
        emit(event, payload);
        return true;
    }

    public void emit(String event, Map<String, Object> payload) {
        if (eventSink == null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", requestId);
        data.put("sessionId", sessionId);
        data.put("seq", seq.incrementAndGet());
        data.put("timestamp", System.currentTimeMillis());
        data.put("event", event);
        if (payload != null) {
            data.putAll(payload);
        }
        try {
            eventSink.accept(data);
        } catch (RuntimeException ignored) {
            // 客户端已断开：事件发送失败不能影响主链路
        }
    }

    /** 对外快照：终态写库只认这里，不再由 controller 猜计数。 */
    public Snapshot snapshot() {
        return new Snapshot(requestId, modelCalls.get(), toolCalls.get(), List.copyOf(toolTrace),
                inputTokens.get(), outputTokens.get(), usageMissing.get(), modelTouched.get(),
                Math.max(0, (System.nanoTime() - arrivedNanos) / 1_000_000L),
                cancelled.get(), cancelReason);
    }

    /** 运行终态快照。 */
    public record Snapshot(String requestId, int modelCalls, int toolCalls,
                           List<Map<String, Object>> toolTrace,
                           int inputTokens, int outputTokens, int usageMissing,
                           boolean modelTouched, long elapsedMs,
                           boolean cancelled, String cancelReason) {
    }

    /** 空上下文仅供测试与纯规则路径使用，不占预算。 */
    public static AiRunContext ruleOnly(String requestId) {
        AiRunContext ctx = new AiRunContext(requestId, "system", null, System.currentTimeMillis(),
                60_000L, 0, 1, null);
        ctx.cancelled.set(false);
        return ctx;
    }

    /** 便于测试注入工具轨迹数量。 */
    public int usageMissing() {
        return usageMissing.get();
    }

    public List<Map<String, Object>> rawTrace() {
        return new ArrayList<>(toolTrace);
    }
}
