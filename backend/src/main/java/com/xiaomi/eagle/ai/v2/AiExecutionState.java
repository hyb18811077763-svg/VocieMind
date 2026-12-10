package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * G3 执行状态：工具尝试、可信指标、证据、条件判定、请求内复用、预算预占、deadline、取消的统一视图。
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

    /** 请求内工具结果复用缓存（key = tool|canonicalArgs|dataView）。 */
    private final Map<String, Map<String, Object>> toolResultCache = new ConcurrentHashMap<>();
    private final Set<String> executedTasks = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Map<String, Object> trustedMetrics = Collections.synchronizedMap(new LinkedHashMap<>());
    private final List<Map<String, Object>> chartSeries = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> evidenceRows = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> evidenceIds = Collections.synchronizedSet(new LinkedHashSet<>());
    private final List<Map<String, Object>> negativeTags = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> rankingRows = Collections.synchronizedList(new ArrayList<>());
    private final List<com.xiaomi.eagle.ai.v2.harness.ResultRegistry.DelegationRecord> delegations =
            Collections.synchronizedList(new ArrayList<>());
    private final Set<com.xiaomi.eagle.ai.v2.harness.ExpertRole> delegatedRoles =
            Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<String> spawnedAgentIds = Collections.synchronizedSet(new LinkedHashSet<>());
    private final AtomicBoolean trendCompleted = new AtomicBoolean(false);
    private final AtomicBoolean usedL6Direct = new AtomicBoolean(false);

    private volatile MetricModels.MetricComputation primaryComputation;
    private volatile MetricModels.MetricComputation previousComputation;
    private volatile MetricPolicy.PolicyVerdict trendPolicyVerdict;
    private volatile Map<String, Object> finalizedDraft;
    private volatile String sourceDataVersion;
    private volatile String workerId;
    private volatile int generation;
    private volatile String resultVersion;
    private volatile com.xiaomi.eagle.ai.v2.harness.RoutePlan approvedRoutePlan;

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
        if (!context.leaseValid()) {
            return "LEASE_LOST";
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
            synchronized (conditionals) {
                conditionals.removeIf(item -> item.ruleId().equals(outcome.ruleId()));
                conditionals.add(outcome);
            }
        }
    }

    public Map<String, Object> cachedToolResult(String cacheKey) {
        return cacheKey == null ? null : toolResultCache.get(cacheKey);
    }

    public void cacheToolResult(String cacheKey, Map<String, Object> result) {
        if (cacheKey != null && result != null) {
            toolResultCache.put(cacheKey, Collections.unmodifiableMap(new LinkedHashMap<>(result)));
        }
    }

    public void markTaskExecuted(String taskId) {
        if (taskId != null && !taskId.isBlank()) {
            executedTasks.add(taskId);
        }
    }

    public Set<String> executedTasks() {
        synchronized (executedTasks) {
            return Set.copyOf(executedTasks);
        }
    }

    public void markUsedL6Direct() {
        usedL6Direct.set(true);
    }

    public boolean usedL6Direct() {
        return usedL6Direct.get();
    }

    public MetricModels.MetricComputation primaryComputation() {
        return primaryComputation;
    }

    public void recordPrimaryComputation(MetricModels.MetricComputation computation) {
        if (computation != null) {
            this.primaryComputation = computation;
            this.usedL6Direct.set(true);
            if (computation.snapshot() != null) {
                String dv = computation.snapshot().dataVersion();
                if (dv != null && !dv.isBlank()) {
                    this.sourceDataVersion = dv.trim();
                }
                String rv = computation.snapshot().resultVersion();
                if (rv != null && !rv.isBlank()) {
                    this.resultVersion = rv.trim();
                }
            }
        }
    }

    public String sourceDataVersion() {
        return sourceDataVersion;
    }

    public void setSourceDataVersion(String sourceDataVersion) {
        if (sourceDataVersion != null && !sourceDataVersion.isBlank()) {
            this.sourceDataVersion = sourceDataVersion.trim();
        }
    }

    /** 绑定本次执行者与代次；终态写入必须带这两个条件。 */
    public void bindLease(String workerId, int generation) {
        this.workerId = workerId;
        this.generation = generation;
    }

    public String workerId() {
        return workerId;
    }

    public int generation() {
        return generation;
    }

    public String resultVersion() {
        return resultVersion;
    }

    public void setResultVersion(String resultVersion) {
        if (resultVersion != null && !resultVersion.isBlank()) {
            this.resultVersion = resultVersion.trim();
        }
    }

    public com.xiaomi.eagle.ai.v2.harness.RoutePlan approvedRoutePlan() {
        return approvedRoutePlan;
    }

    public void pinRoutePlan(com.xiaomi.eagle.ai.v2.harness.RoutePlan plan) {
        if (plan != null) {
            this.approvedRoutePlan = plan;
        }
    }

    public void recordDelegation(com.xiaomi.eagle.ai.v2.harness.ResultRegistry.DelegationRecord rec) {
        if (rec == null) {
            return;
        }
        delegations.add(rec);
        if (rec.allowed() && rec.role() != null) {
            delegatedRoles.add(rec.role());
            if ("agent_spawn".equals(rec.action()) && rec.agentId() != null && !rec.agentId().isBlank()) {
                spawnedAgentIds.add(rec.agentId().trim());
            }
        }
    }

    public List<com.xiaomi.eagle.ai.v2.harness.ResultRegistry.DelegationRecord> delegations() {
        synchronized (delegations) {
            return List.copyOf(delegations);
        }
    }

    public Set<com.xiaomi.eagle.ai.v2.harness.ExpertRole> delegatedRoles() {
        synchronized (delegatedRoles) {
            return Set.copyOf(delegatedRoles);
        }
    }

    public Set<String> spawnedAgentIds() {
        synchronized (spawnedAgentIds) {
            return Set.copyOf(spawnedAgentIds);
        }
    }

    public MetricModels.MetricComputation previousComputation() {
        return previousComputation;
    }

    public void recordPreviousComputation(MetricModels.MetricComputation computation) {
        if (computation != null) {
            this.previousComputation = computation;
        }
    }

    public MetricPolicy.PolicyVerdict trendPolicyVerdict() {
        return trendPolicyVerdict;
    }

    public boolean trendCompleted() {
        return trendCompleted.get();
    }

    public void recordTrendPolicy(MetricPolicy.PolicyVerdict verdict) {
        this.trendPolicyVerdict = verdict;
        this.trendCompleted.set(true);
    }

    public void markTrendCompleted() {
        this.trendCompleted.set(true);
    }

    public void putTrustedMetrics(Map<String, Object> metrics) {
        if (metrics != null && !metrics.isEmpty()) {
            synchronized (trustedMetrics) {
                trustedMetrics.putAll(metrics);
            }
        }
    }

    public Map<String, Object> trustedMetrics() {
        synchronized (trustedMetrics) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(trustedMetrics));
        }
    }

    public void addChartSeries(Map<String, Object> chart) {
        if (chart != null && !chart.isEmpty()) {
            chartSeries.add(Collections.unmodifiableMap(new LinkedHashMap<>(chart)));
        }
    }

    public List<Map<String, Object>> chartSeries() {
        synchronized (chartSeries) {
            return List.copyOf(chartSeries);
        }
    }

    public void addEvidenceRows(List<Map<String, Object>> rows, List<String> ids) {
        if (rows != null && !rows.isEmpty()) {
            rows.forEach(row -> evidenceRows.add(Collections.unmodifiableMap(new LinkedHashMap<>(row))));
        }
        if (ids != null) {
            ids.stream().filter(id -> id != null && !id.isBlank()).forEach(evidenceIds::add);
        }
    }

    public List<Map<String, Object>> evidenceRows() {
        synchronized (evidenceRows) {
            return List.copyOf(evidenceRows);
        }
    }

    public List<String> evidenceIds() {
        synchronized (evidenceIds) {
            return List.copyOf(evidenceIds);
        }
    }

    public void setNegativeTags(List<Map<String, Object>> tags) {
        synchronized (negativeTags) {
            negativeTags.clear();
            if (tags != null) {
                tags.forEach(t -> negativeTags.add(Collections.unmodifiableMap(new LinkedHashMap<>(t))));
            }
        }
    }

    public List<Map<String, Object>> negativeTags() {
        synchronized (negativeTags) {
            return List.copyOf(negativeTags);
        }
    }

    public void setRankingRows(List<Map<String, Object>> rows) {
        synchronized (rankingRows) {
            rankingRows.clear();
            if (rows != null) {
                rows.forEach(r -> rankingRows.add(Collections.unmodifiableMap(new LinkedHashMap<>(r))));
            }
        }
    }

    public List<Map<String, Object>> rankingRows() {
        synchronized (rankingRows) {
            return List.copyOf(rankingRows);
        }
    }

    public synchronized boolean finalizeOnce(Map<String, Object> draft) {
        if (finalizedDraft != null || draft == null) {
            return false;
        }
        finalizedDraft = Collections.unmodifiableMap(new LinkedHashMap<>(draft));
        return true;
    }

    public Map<String, Object> finalizedDraft() {
        return finalizedDraft;
    }

    public boolean hasAnyTrustedFact() {
        return primaryComputation != null || !trustedMetrics.isEmpty() || !evidenceIds.isEmpty()
                || !chartSeries.isEmpty() || !negativeTags.isEmpty() || !rankingRows.isEmpty();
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
        map.put("executedTasks", executedTasks());
        map.put("usedL6Direct", usedL6Direct());
        map.put("remainingMs", remainingMillis());
        map.put("cancelled", cancelled());
        map.put("blockReason", blockReason());
        map.put("sourceDataVersion", sourceDataVersion);
        map.put("resultVersion", resultVersion);
        map.put("planVersion", approvedRoutePlan == null ? null : approvedRoutePlan.planVersion());
        map.put("delegations", delegations());
        return map;
    }
}
