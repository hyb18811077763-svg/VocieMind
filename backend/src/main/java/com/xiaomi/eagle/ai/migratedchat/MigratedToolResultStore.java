package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Observation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本次请求的工具结果仓库：模型只能看到摘要文本，答案里的数字和证据都从这里取。
 *
 * <p>来源包 {@code ToolResultStore} 的等价实现。分开存放而不是一张大 Map：
 * 门禁要分别核对「指标是否取过」「评论是否查过」「图表是否有数据点」，
 * 混在一起时这三件事会互相掩盖。
 */
public class MigratedToolResultStore {

    /** 指标键 → 值（扁平），以及带口径的结构化版本。 */
    private final Map<String, Object> metrics = new LinkedHashMap<>();
    private final Map<String, Object> metricDetail = new LinkedHashMap<>();
    private final Map<String, Object> chart = new LinkedHashMap<>();
    private final List<Map<String, Object>> tags = new ArrayList<>();
    private final List<MigratedChatModels.TagStat> tagStats = new ArrayList<>();
    private final List<Map<String, Object>> ranking = new ArrayList<>();
    private final List<Map<String, Object>> evidence = new ArrayList<>();
    private final List<Observation> observations = new ArrayList<>();
    private final Set<String> reviewIds = new LinkedHashSet<>();
    private final Set<String> toolsCalled = new LinkedHashSet<>();
    private final Set<String> providedOutputs = new LinkedHashSet<>();
    /** 工具的真实执行范围与结果规模：门禁据此核对「查过的」和「说了的」一致。 */
    private final Map<String, Map<String, Object>> toolScopes = new LinkedHashMap<>();
    /** 逐项交付的人工说明：条件跳过、范围越界等，由工具会话写入。 */
    private final Map<String, String> deliverableNotes = new LinkedHashMap<>();
    /** 本轮条件判定（只有条件任务才有值）。 */
    private MigratedChatModels.Condition reasonCondition;

    /**
     * 迟到结果保护：工具在独立线程执行，超时后 {@link #invalidate()} 让仍在跑的调用写不进结果，
     * 避免「已经判超时/已取消」的答案被迟到取数覆盖。
     */
    private final java.util.concurrent.atomic.AtomicLong generation =
            new java.util.concurrent.atomic.AtomicLong(1L);
    private final ThreadLocal<Long> boundGeneration = new ThreadLocal<>();

    public long generation() {
        return generation.get();
    }

    public void bindGeneration(long value) {
        boundGeneration.set(value);
    }

    public void unbindGeneration() {
        boundGeneration.remove();
    }

    /** 让当前绑定代次的写入全部失效。 */
    /**
     * 同步执行下的「迟到回滚」：工具在调用线程跑完才发现超时，此时结果已经写进来了，
     * 必须恢复到调用前的状态，否则超时结果照样会出现在答案里。
     */
    public Checkpoint checkpoint() {
        return new Checkpoint(new LinkedHashMap<>(metrics), new LinkedHashMap<>(metricDetail),
                new LinkedHashMap<>(chart), tags.size(), tagStats.size(), ranking.size(),
                evidence.size(), observations.size(), new LinkedHashSet<>(reviewIds),
                new LinkedHashSet<>(toolsCalled), new LinkedHashSet<>(providedOutputs),
                new LinkedHashMap<>(toolScopes), new LinkedHashMap<>(deliverableNotes));
    }

    public void rollback(Checkpoint cp) {
        if (cp == null) {
            return;
        }
        restore(metrics, cp.metrics());
        restore(metricDetail, cp.metricDetail());
        restore(chart, cp.chart());
        truncate(tags, cp.tags());
        truncate(tagStats, cp.tagStats());
        truncate(ranking, cp.ranking());
        truncate(evidence, cp.evidence());
        truncate(observations, cp.observations());
        reviewIds.retainAll(cp.reviewIds());
        toolsCalled.retainAll(cp.toolsCalled());
        providedOutputs.retainAll(cp.providedOutputs());
        restore(toolScopes, cp.toolScopes());
        restore(deliverableNotes, cp.deliverableNotes());
    }

    private static <K, V> void restore(Map<K, V> target, Map<K, V> snapshot) {
        target.clear();
        target.putAll(snapshot);
    }

    private static <T> void truncate(List<T> target, int size) {
        while (target.size() > size) {
            target.remove(target.size() - 1);
        }
    }

    /** 调用前的状态快照，用于超时回滚。 */
    public record Checkpoint(
            Map<String, Object> metrics,
            Map<String, Object> metricDetail,
            Map<String, Object> chart,
            int tags,
            int tagStats,
            int ranking,
            int evidence,
            int observations,
            Set<String> reviewIds,
            Set<String> toolsCalled,
            Set<String> providedOutputs,
            Map<String, Map<String, Object>> toolScopes,
            Map<String, String> deliverableNotes) {
    }

    public void invalidate() {
        generation.incrementAndGet();
    }

    private boolean stale() {
        Long bound = boundGeneration.get();
        return bound != null && bound != generation.get();
    }

    /** finalize_answer 的原始参数；为空表示模型没提交结论。 */
    private Map<String, Object> finalDraft;

    public void putMetrics(Map<String, Object> values, Map<String, Object> detail) {
        if (stale()) {
            return;
        }
        if (values != null) {
            metrics.putAll(values);
            metrics.keySet().forEach(k -> providedOutputs.add("metrics"));
        }
        if (detail != null) {
            metricDetail.putAll(detail);
        }
    }

    public void putChart(Map<String, Object> series) {
        if (stale()) {
            return;
        }
        if (series != null && !series.isEmpty()) {
            chart.putAll(series);
            providedOutputs.add("chart");
        }
    }

    public void addTags(List<Map<String, Object>> rows) {
        if (stale()) {
            return;
        }
        if (rows != null && !rows.isEmpty()) {
            tags.addAll(rows);
            providedOutputs.add("tags");
        }
    }

    public void addRanking(List<Map<String, Object>> rows) {
        if (stale()) {
            return;
        }
        if (rows != null && !rows.isEmpty()) {
            ranking.addAll(rows);
            providedOutputs.add("ranking");
        }
    }

    public void addEvidence(List<Map<String, Object>> rows, List<String> ids) {
        if (stale()) {
            return;
        }
        if (rows != null && !rows.isEmpty()) {
            evidence.addAll(rows);
            providedOutputs.add("evidence");
        }
        if (ids != null) {
            reviewIds.addAll(ids);
        }
    }

    public void addComparison(Map<String, Object> comparison) {
        if (stale()) {
            return;
        }
        if (comparison != null && !comparison.isEmpty()) {
            metricDetail.put("comparison", comparison);
            providedOutputs.add("comparison");
        }
    }

    public void addObservation(Observation observation) {
        if (stale()) {
            return;
        }
        if (observation != null) {
            observations.add(observation);
            toolsCalled.add(observation.tool());
        }
    }

    public void markTool(String tool) {
        if (stale()) {
            return;
        }
        if (tool != null) {
            toolsCalled.add(tool);
        }
    }

    public boolean calledTool(String tool) {
        return toolsCalled.contains(tool);
    }

    /** 只有 finalize_answer 能设置结论，重复提交以第一次为准（避免模型反复改口）。 */
    public boolean finalize(Map<String, Object> draft) {
        if (finalDraft != null) {
            return false;
        }
        finalDraft = draft == null ? Map.of() : draft;
        providedOutputs.add("answer");
        return true;
    }

    public boolean finalized() {
        return finalDraft != null;
    }

    public Map<String, Object> finalDraft() {
        return finalDraft == null ? Map.of() : finalDraft;
    }

    public Map<String, Object> metrics() {
        return metrics;
    }

    public Map<String, Object> metricDetail() {
        return metricDetail;
    }

    public Map<String, Object> chart() {
        return chart;
    }

    public List<Map<String, Object>> tags() {
        return tags;
    }

    public List<Map<String, Object>> ranking() {
        return ranking;
    }

    public List<Map<String, Object>> evidence() {
        return evidence;
    }

    public List<Observation> observations() {
        return observations;
    }

    public Set<String> reviewIds() {
        return reviewIds;
    }

    public Set<String> providedOutputs() {
        return providedOutputs;
    }

    public Set<String> toolsCalled() {
        return toolsCalled;
    }

    /** 记录工具的真实执行范围：start/end/status/elapsed/rows，门禁和运行记录都用它。 */
    public void recordScope(String tool, Map<String, Object> scope) {
        if (stale() || tool == null || scope == null) {
            return;
        }
        toolScopes.put(tool, new LinkedHashMap<>(scope));
    }

    public Map<String, Map<String, Object>> toolScopes() {
        return toolScopes;
    }

    /** 条件不成立时把已经取到的标签结果剔除：取到了也不能展示，否则等于绕过条件。 */
    public void clearTags() {
        tags.clear();
        tagStats.clear();
        providedOutputs.remove("tags");
    }

    public void addTagStats(List<MigratedChatModels.TagStat> rows) {
        if (stale() || rows == null || rows.isEmpty()) {
            return;
        }
        tagStats.addAll(rows);
    }

    public List<MigratedChatModels.TagStat> tagStats() {
        return tagStats;
    }

    /** 给某项交付物留一句说明（条件跳过、范围越界、超时等）。 */
    public void note(String deliverable, String reason) {
        if (deliverable == null || reason == null) {
            return;
        }
        deliverableNotes.put(deliverable, reason);
    }

    public Map<String, String> deliverableNotes() {
        return deliverableNotes;
    }

    public void reasonCondition(MigratedChatModels.Condition condition) {
        this.reasonCondition = condition;
    }

    public MigratedChatModels.Condition reasonCondition() {
        return reasonCondition;
    }

    public boolean isEmpty() {
        return metrics.isEmpty() && chart.isEmpty() && tags.isEmpty() && ranking.isEmpty()
                && evidence.isEmpty() && finalDraft == null;
    }

    /** 比 isEmpty 更严格：一个可用的数据点都没有，才允许判「无数据」。 */
    public boolean hasAnyFact() {
        return !metrics.isEmpty() || !chart.isEmpty() || !tags.isEmpty() || !ranking.isEmpty()
                || !evidence.isEmpty();
    }
}
