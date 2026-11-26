package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.AnalysisResult;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Condition;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ConditionVerdict;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Deliverable;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.DeliverableStatus;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.MetricPolicy;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Status;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 结果门禁：答案出厂前的最后一道检查。
 *
 * <p>来源包 {@code ResultGateService} 的等价实现，只做五件事：
 * <ol>
 *   <li>逐项交付（G4）：每项产物单独记状态与原因，个别失败只降级为部分完成，不整体报废；</li>
 *   <li>统计一致性：差评率必须等于差评数/总量，标签占比必须等于「标签负面数/全部负面数」；</li>
 *   <li>结论方向：比率上升不能说「改善」，这是最容易骗过评审的一类错误；</li>
 *   <li>证据引用：只能引用本工具链真的查到过的评论，且必须落在计划范围里；</li>
 *   <li>条件任务：条件为假/未知时，原因交付记 SKIPPED / NOT_TRIGGERED，而不是记失败。</li>
 * </ol>
 *
 * <p>门禁不重算业务指标，只核对「答案里写的」和「工具返回的」是否一致；
 * 需要重算时说明口径实现有 bug，应该改 toolbox，而不是在门禁里打补丁。
 */
@Service
@RequiredArgsConstructor
public class MigratedResultGateService {

    /** 比率与计数重算允许的误差（百分点）。 */
    private static final double RATE_TOLERANCE = 0.5d;

    /** 交付物名称到中文标签：页面直接展示，不需要前端再建一份映射。 */
    private static final Map<String, String> LABELS = Map.of(
            "metrics", "指标汇总",
            "chart", "趋势",
            "tags", "标签分布",
            "evidence", "评论证据",
            "comparison", "周期对比",
            "ranking", "商品排行",
            "answer", "结论");

    /** 门禁输出：可直接用于组装响应。 */
    public record Gated(
            Status status,
            String answer,
            List<String> findings,
            List<String> limitations,
            List<String> evidenceIds,
            List<Map<String, Object>> evidenceRows,
            Map<String, Object> metrics,
            Map<String, Object> chart,
            List<Map<String, Object>> tags,
            List<Map<String, Object>> ranking,
            List<Map<String, Object>> deliverables,
            List<Map<String, Object>> tagStats,
            String rejection) {

        public boolean usable() {
            return status != Status.FAILED;
        }
    }

    public Gated check(AnalysisResult result, RoutePlan plan, MigratedToolResultStore store) {
        List<String> limitations = new ArrayList<>(result.limitations() == null ? List.of() : result.limitations());
        Map<String, Object> metrics = result.metrics() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(result.metrics());
        Map<String, Object> draft = store.finalDraft();
        String answer = text(draft.get("answer"));
        List<String> findings = strings(draft.get("key_findings"));
        List<String> evidenceIds = strings(draft.get("evidence_review_ids"));
        boolean hasFact = store.hasAnyFact();

        if (!hasFact && !StringUtils.hasText(answer)) {
            return new Gated(Status.NO_DATA,
                    "这个范围内没有取到可用数据，无法给出结论。可以换一个时间窗，或改用品类（护肤精华 / 粉底液 / 口红）再问一次。",
                    List.of(), List.of("本期与对比期均无评论数据"), List.of(), List.of(),
                    metrics, result.chart(), List.of(), List.of(), deliverables(plan, store, true),
                    List.of(), null);
        }

        // 1. 逐项交付：必交付项单独判定，个别失败只降级。
        List<Map<String, Object>> deliverables = deliverables(plan, store, false);
        Set<String> missing = new LinkedHashSet<>();
        for (String required : plan.requiredOutputs()) {
            if (!store.providedOutputs().contains(required)) {
                missing.add(required);
                limitations.add(missingNote(required, plan, store));
            }
        }

        // 2. 统计一致性：关键比率不一致时按工具口径重算，并把「改了什么」写进限制。
        reviseBadRate(metrics, limitations);

        // 3. 标签占比：占比的分母必须是同范围全部负面评论，不是该标签自己的评论数。
        List<Map<String, Object>> tags = store.tags();
        for (Map<String, Object> row : tags) {
            Double share = number(row.get("sharePct"));
            Double negativeCount = number(row.get("negativeCount"));
            Double negativeTotal = number(row.get("negativeTotal"));
            if (share == null || negativeCount == null || negativeTotal == null || negativeTotal <= 0d) {
                continue;
            }
            double recomputed = Math.round(negativeCount / negativeTotal * 10000d) / 100d;
            if (Math.abs(recomputed - share) > RATE_TOLERANCE) {
                row.put("sharePct", recomputed);
                limitations.add("标签「" + row.get("tagName") + "」占比与分母不一致，已按「负向条数 ÷ 全部负面评论」重算");
            }
        }

        // 4. 结论方向
        Double delta = comparisonDelta(store);
        if (delta != null && StringUtils.hasText(answer)) {
            String fixed = checkDirection(answer, delta);
            if (!fixed.equals(answer)) {
                limitations.add("结论方向与取数结果不一致，已按实测差值改回");
                answer = fixed;
            }
        }

        // 5. 证据引用：只认本链路查到过的评论，且落在计划范围里。
        List<Map<String, Object>> scopedRows = scopeEvidence(store.evidence(), plan, limitations);
        Set<String> seen = new LinkedHashSet<>(store.reviewIds());
        scopedRows.forEach(r -> seen.add(String.valueOf(r.get("id"))));
        List<String> legal = new ArrayList<>();
        int dropped = 0;
        for (String id : evidenceIds) {
            if (seen.contains(id)) {
                legal.add(id);
            } else {
                dropped++;
            }
        }
        if (dropped > 0) {
            limitations.add("有 " + dropped + " 条引用未能对上已查询的评论，已从答案中移除");
        }

        // 6. 策略：差评率高时要求有原因解释（没解释就补一句提示，不拦答案）
        for (MetricPolicy policy : plan.policies()) {
            if (!"EXPLAIN_REASONS".equals(policy.action())) {
                continue;
            }
            Double value = number(metrics.get(policy.metricCode()));
            if (value != null && value > policy.threshold() && store.tags().isEmpty()) {
                limitations.add("差评率高于 " + policy.threshold() + "%，但本轮没有取到标签分布，原因待补充");
            }
        }

        if (!StringUtils.hasText(answer)) {
            answer = fallbackAnswer(metrics, store);
            limitations.add("模型未提交结论，已用取数结果生成摘要");
        }

        Status status = statusOf(missing, deliverables, hasFact, store);
        // 门禁动手改过数字/删过证据：这类答案属于「部分可信」，不能报 OK。
        if (status == Status.OK && limitations.stream().anyMatch(l -> l.contains("已按") || l.contains("已从"))) {
            status = Status.PARTIAL;
        }
        return new Gated(status, answer,
                findings.isEmpty() ? derivedFindings(metrics, store) : findings,
                dedupe(limitations), legal, scopedRows, metrics, result.chart(), tags,
                store.ranking(), deliverables, tagStatsOf(store), null);
    }

    /** 差评率自相矛盾时按「差评数 ÷ 总量」重算，并说明改了什么。 */
    private void reviseBadRate(Map<String, Object> metrics, List<String> limitations) {
        Double badRate = number(metrics.get("badRate"));
        Double badCount = number(metrics.get("badCount"));
        Double total = number(metrics.get("totalComments"));
        if (badRate == null || badCount == null || total == null || total <= 0) {
            return;
        }
        double recomputed = Math.round(badCount / total * 10000d) / 100d;
        if (Math.abs(recomputed - badRate) > RATE_TOLERANCE) {
            metrics.put("badRate", recomputed);
            limitations.add("差评率与评论数校验不一致，已按「差评数 ÷ 评论总量」重算为 " + recomputed + "%");
        }
    }

    /**
     * 逐项交付清单：只列本轮计划真正要求的产物，外加结论。
     * 条件任务里被跳过的原因交付记 SKIPPED / NOT_TRIGGERED，不算失败。
     */
    private List<Map<String, Object>> deliverables(RoutePlan plan, MigratedToolResultStore store,
                                                   boolean noData) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Condition condition = store.reasonCondition();
        for (String required : plan.requiredOutputs()) {
            String note = store.deliverableNotes().get(required);
            DeliverableStatus status;
            if (noData) {
                status = DeliverableStatus.FAILED;
            } else if (store.providedOutputs().contains(required)) {
                status = note == null ? DeliverableStatus.DELIVERED : DeliverableStatus.PARTIAL;
                if (status == DeliverableStatus.DELIVERED && windowDependent(required) && coverageLimited(plan)) {
                    status = DeliverableStatus.PARTIAL;
                    note = "数据覆盖不足，只展示已覆盖范围内的结果";
                }
            } else if (condition != null && plan.template() == Template.TREND_THEN_REASONS
                    && "CONDITIONAL".equals(String.valueOf(plan.conditionRules().get("reasonMode")))
                    && condition.verdict() != ConditionVerdict.TRUE) {
                // 条件任务的原因交付：假 → SKIPPED，判不了 → NOT_TRIGGERED，两种都不算缺交付。
                status = condition.verdict() == ConditionVerdict.FALSE
                        ? DeliverableStatus.SKIPPED : DeliverableStatus.NOT_TRIGGERED;
                if (note == null) {
                    note = condition.reason();
                }
            } else if (note != null) {
                status = DeliverableStatus.FAILED;
            } else {
                status = DeliverableStatus.PARTIAL;
            }
            rows.add(Deliverable.of(required, LABELS.getOrDefault(required, required), status,
                    note == null ? defaultReason(required, status) : note).toMap());
        }
        // 条件任务额外记一条条件结论，页面据此解释「为什么没有原因分析」。
        if (condition != null && plan.template() == Template.TREND_THEN_REASONS) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "reason_condition");
            row.put("label", "原因触发条件");
            row.put("status", condition.verdict().name());
            row.put("reason", condition.reason());
            row.put("detail", condition.toMap());
            rows.add(row);
        }
        return rows;
    }

    private String defaultReason(String name, DeliverableStatus status) {
        return switch (status) {
            case DELIVERED -> null;
            case SKIPPED -> "条件不成立，按规则跳过";
            case NOT_TRIGGERED -> "条件未触发，未执行该项取数";
            case UNKNOWN -> "条件无法判定";
            case FAILED -> "该项取数失败";
            case PARTIAL -> "该项只覆盖部分范围";
        };
    }

    private String missingNote(String required, RoutePlan plan, MigratedToolResultStore store) {
        String note = store.deliverableNotes().get(required);
        if (note != null) {
            return note;
        }
        return switch (required) {
            case "evidence" -> "本轮没有检索到可引用的评论原文";
            case "chart" -> "本轮没有取到可绘制的走势数据";
            case "ranking" -> "本轮没有取到可用于排行的商品数据";
            case "tags" -> "本轮没有取到可用的标签分布";
            case "comparison" -> missingComparison(plan);
            default -> "本轮缺少「" + LABELS.getOrDefault(required, required) + "」";
        };
    }

    /** 逐条按计划窗口过滤证据：范围越界的行不进最终展示。 */
    private List<Map<String, Object>> scopeEvidence(List<Map<String, Object>> rows, RoutePlan plan,
                                                    List<String> limitations) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        LocalDate start = plan.scope().start();
        LocalDate end = plan.scope().end();
        if (start == null || end == null) {
            return rows;
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        int out = 0;
        for (Map<String, Object> row : rows) {
            LocalDate day = dateOf(row.get("publishTime"));
            if (day != null && (day.isBefore(start) || day.isAfter(end))) {
                out++;
                continue;
            }
            kept.add(row);
        }
        if (out > 0) {
            limitations.add("有 " + out + " 条证据评论不在计划时间窗内，已从展示中移除");
        }
        return kept;
    }

    private Status statusOf(Set<String> missing, List<Map<String, Object>> deliverables,
                            boolean hasFact, MigratedToolResultStore store) {
        if (!hasFact) {
            return Status.NO_DATA;
        }
        // 条件跳过与未触发是「按规则没做」，不是缺交付；只有真正缺项/失败才降级为部分完成。
        boolean anyIncomplete = deliverables.stream()
                .filter(d -> !"reason_condition".equals(d.get("name")))
                .anyMatch(d -> {
                    String value = String.valueOf(d.get("status"));
                    return !DeliverableStatus.DELIVERED.name().equals(value)
                            && !DeliverableStatus.SKIPPED.name().equals(value)
                            && !DeliverableStatus.NOT_TRIGGERED.name().equals(value);
                });
        // 关键查询失败且没有任何可信结果：整条答案不可用，交给控制器回落兜底。
        boolean nothingTrusted = store.metrics().isEmpty() && store.tags().isEmpty()
                && store.evidence().isEmpty() && store.ranking().isEmpty() && store.chart().isEmpty();
        if (nothingTrusted) {
            return Status.FAILED;
        }
        return anyIncomplete ? Status.PARTIAL : Status.OK;
    }

    /** 对比期为空时给一句人能看懂的限制，而不是「部分完成」四个字。 */
    private String missingComparison(RoutePlan plan) {
        if (plan.scope().compareStart() != null
                && Boolean.FALSE.equals(plan.conditionRules().get("compareWindowAvailable"))) {
            return "对比期超出数据可用区间，本次只给本期结果";
        }
        return "本轮没有取到对比期数据";
    }

    private Double comparisonDelta(MigratedToolResultStore store) {
        Object comparison = store.metricDetail().get("comparison");
        if (comparison instanceof Map<?, ?> map) {
            Object delta = map.get("badRateDelta");
            if (delta instanceof Number n) {
                return n.doubleValue();
            }
        }
        return null;
    }

    /**
     * 方向一致性：差值 >0（变差）时不允许出现「下降 / 改善 / 收窄」，反之亦然。
     * 只在文案明确说反了的时候改，不因为一句话里同时出现两个方向词就乱改。
     */
    String checkDirection(String answer, double delta) {
        String text = answer;
        if (delta > 0.2d) {
            for (String wrong : List.of("差评率下降", "差评率降低", "有所改善", "情况改善", "差评减少")) {
                if (text.contains(wrong)) {
                    return text.replace(wrong, "差评率上升");
                }
            }
        } else if (delta < -0.2d) {
            for (String wrong : List.of("差评率上升", "差评率升高", "变差", "恶化", "差评增加")) {
                if (text.contains(wrong)) {
                    return text.replace(wrong, "差评率下降");
                }
            }
        }
        return text;
    }

    private String fallbackAnswer(Map<String, Object> metrics, MigratedToolResultStore store) {
        if (!metrics.isEmpty()) {
            return "本期评论 " + metrics.get("totalComments") + " 条，差评 " + metrics.get("badCount")
                    + " 条，差评率 " + metrics.get("badRate") + "%，PSI " + metrics.get("psi") + "。";
        }
        if (!store.ranking().isEmpty()) {
            Map<String, Object> top = store.ranking().get(0);
            return "排行第一的是 " + top.get("name") + "，差评率 " + top.get("badRate") + "%，评论 "
                    + top.get("total") + " 条。";
        }
        if (!store.tags().isEmpty()) {
            Map<String, Object> top = store.tags().get(0);
            return "差评最集中的标签是 " + top.get("tagName") + "，负向 " + top.get("negativeCount")
                    + " 条，占全部负面评论 " + top.get("sharePct") + "%。";
        }
        if (!store.evidence().isEmpty()) {
            return "本轮检索到 " + store.evidence().size() + " 条相关评论，详见下方原话。";
        }
        return "本轮没有取到可用数据。";
    }

    private List<String> derivedFindings(Map<String, Object> metrics, MigratedToolResultStore store) {
        List<String> findings = new ArrayList<>();
        if (!metrics.isEmpty()) {
            findings.add("评论 " + metrics.get("totalComments") + " 条，差评 " + metrics.get("badCount") + " 条");
            findings.add("差评率 " + metrics.get("badRate") + "%，PSI " + metrics.get("psi"));
        }
        if (!store.tags().isEmpty()) {
            Map<String, Object> top = store.tags().get(0);
            findings.add("主要负向标签：" + top.get("tagName") + "（" + top.get("negativeCount")
                    + "/" + top.get("negativeTotal") + "）");
        }
        if (!store.ranking().isEmpty()) {
            findings.add("排行第一：" + store.ranking().get(0).get("name"));
        }
        return findings;
    }

    private List<Map<String, Object>> tagStatsOf(MigratedToolResultStore store) {
        List<Map<String, Object>> rows = new ArrayList<>();
        store.tagStats().forEach(stat -> rows.add(stat.toMap()));
        return rows;
    }

    private LocalDate dateOf(Object raw) {
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw);
        if (text.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<String> dedupe(List<String> list) {
        return new ArrayList<>(new LinkedHashSet<>(list));
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    @SuppressWarnings("unchecked")
    private List<String> strings(Object value) {
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null && StringUtils.hasText(String.valueOf(item))) {
                    out.add(String.valueOf(item).trim());
                }
            }
            return out;
        }
        if (value instanceof String s && StringUtils.hasText(s)) {
            return List.of(s.trim());
        }
        return List.of();
    }

    private Double number(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 供单测与网关复用的标签统计规范化（分母为空时按 0 处理，不除零）。 */
    public static double shareOf(long negativeCount, long negativeTotal) {
        if (negativeTotal <= 0L) {
            return 0d;
        }
        return Math.round(negativeCount * 10000d / negativeTotal) / 100d;
    }

    /** 与时间窗相关的交付物：覆盖不足时降级为部分完成。 */
    private static boolean windowDependent(String name) {
        return "chart".equals(name) || "metrics".equals(name) || "comparison".equals(name);
    }

    private static boolean coverageLimited(RoutePlan plan) {
        Object raw = plan.conditionRules().get("coverageLimitations");
        return raw instanceof List<?> list && !list.isEmpty();
    }

    /** 交付标签映射，网关写响应时复用。 */
    public static String labelOf(String name) {
        return LABELS.getOrDefault(name, name);
    }
}
