package com.xiaomi.eagle.ai.migratedchat;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 迁移链路（来源：xmyy-agent chat 包）里跨类传递的领域类型。
 *
 * <p>为什么集中在一个文件：这些 record 只在本包内流转，拆成十几个文件会让「一次问答的
 * 状态机」被切碎；评审时同一屏能看完路由草稿、计划、预算、观测和结果状态。
 *
 * <p>命名与来源包保持一一对应，便于回查来源实现：
 * {@code RouteDraft/RoutePlan/AnalysisResult/ToolBudget/Observation}。
 */
public final class MigratedChatModels {

    private MigratedChatModels() {
    }

    /** 分析模板：来源包 RoutePlanBuilder 的模板枚举等价物。 */
    public enum Template {
        COMMENT_LIST,
        STAT_SUMMARY,
        SINGLE_TREND,
        COMPARISON,
        PRODUCT_RANKING,
        TAG_BREAKDOWN,
        /** 先看趋势、再解释原因：来源包的「trend_then_reasons」。 */
        TREND_THEN_REASONS,
        UNKNOWN
    }

    /** 结论状态：成功、部分完成、无数据、待补参、失败。取消是独立终态，不在这里。 */
    public enum Status {
        OK,
        PARTIAL,
        NO_DATA,
        NEED_CLARIFICATION,
        FAILED
    }

    /** 本轮问题是新问题，还是在回答上一轮的补参追问。 */
    public enum Intent {
        NEW_QUESTION,
        CLARIFICATION_ANSWER
    }

    /** 工具白名单：名称即模型可见的 function name，改名等于改提示词。 */
    public enum ToolName {
        SEARCH_REVIEWS("search_reviews"),
        SUMMARIZE_METRICS("summarize_metrics"),
        GET_TREND("get_trend"),
        COMPARE_PERIODS("compare_periods"),
        TAG_BREAKDOWN("tag_breakdown"),
        PRODUCT_RANKING("product_ranking"),
        REVIEW_DETAIL("review_detail"),
        FINALIZE_ANSWER("finalize_answer");

        private final String wireName;

        ToolName(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static ToolName of(String name) {
            if (name == null) {
                return null;
            }
            for (ToolName t : values()) {
                if (t.wireName.equalsIgnoreCase(name.trim()) || t.name().equalsIgnoreCase(name.trim())) {
                    return t;
                }
            }
            return null;
        }
    }

    /**
     * 查询口径：商品、品类、关键词、情感、时间窗、对比窗、粒度。
     *
     * <p>所有日期都是已校验的绝对日期——模型不给日期时由计划构建器按「数据集最新一天」补齐，
     * 工具里不再做「今天」推断，避免同一请求内跨零点导致两段口径不一致。
     */
    public record QueryScope(
            String productName,
            String sku,
            Long productId,
            String categoryName,
            Long categoryId,
            String keyword,
            Integer sentiment,
            LocalDate start,
            LocalDate end,
            LocalDate compareStart,
            LocalDate compareEnd,
            String granularity,
            /** 本轮取数数据集：工具、证据、日报口径必须一致，不能各自回落到默认数据集。 */
            String datasetKey) {

        /** 兼容旧调用：不带数据集时由取数端按配置的默认数据集兜底。 */
        public QueryScope(String productName, String sku, Long productId, String categoryName, Long categoryId,
                          String keyword, Integer sentiment, LocalDate start, LocalDate end,
                          LocalDate compareStart, LocalDate compareEnd, String granularity) {
            this(productName, sku, productId, categoryName, categoryId, keyword, sentiment,
                    start, end, compareStart, compareEnd, granularity, null);
        }

        public QueryScope withKeyword(String newKeyword) {
            return new QueryScope(productName, sku, productId, categoryName, categoryId, newKeyword, sentiment,
                    start, end, compareStart, compareEnd, granularity, datasetKey);
        }

        public QueryScope withProduct(String name, String newSku, Long id) {
            return new QueryScope(name, newSku, id, categoryName, categoryId, keyword, sentiment,
                    start, end, compareStart, compareEnd, granularity, datasetKey);
        }

        public QueryScope withDays(int days, LocalDate anchor) {
            LocalDate endDate = anchor;
            LocalDate startDate = anchor.minusDays(Math.max(days, 1) - 1L);
            return new QueryScope(productName, sku, productId, categoryName, categoryId, keyword, sentiment,
                    startDate, endDate, startDate.minusDays(days), startDate.minusDays(1), granularity, datasetKey);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("productName", productName);
            m.put("sku", sku);
            m.put("productId", productId);
            m.put("categoryName", categoryName);
            m.put("categoryId", categoryId);
            m.put("keyword", keyword);
            m.put("sentiment", sentiment);
            m.put("startDate", start == null ? null : start.toString());
            m.put("endDate", end == null ? null : end.toString());
            m.put("compareStart", compareStart == null ? null : compareStart.toString());
            m.put("compareEnd", compareEnd == null ? null : compareEnd.toString());
            m.put("granularity", granularity);
            m.put("datasetKey", datasetKey);
            return m;
        }
    }

    /** 路由输出。slots 保留模型原始槽位，便于审计「模型给了什么」而不是只看我们认了什么。 */
    public record RouteDraft(
            Intent intent,
            Template template,
            Map<String, Object> slots,
            List<String> missingSlots,
            String clarificationQuestion,
            double confidence) {

        public static RouteDraft unknown(String question) {
            return new RouteDraft(Intent.NEW_QUESTION, Template.UNKNOWN, Map.of(), List.of(), question, 0.0);
        }

        public boolean needsClarification() {
            return missingSlots != null && !missingSlots.isEmpty();
        }
    }

    /** 待补参草案：存进 answer_json，下一轮合并；过期/换数据集/换版本即作废。 */
    public record PendingDraft(
            String originalQuestion,
            RouteDraft draft,
            int round,
            String datasetVersion,
            String promptVersion,
            long createdAtMillis,
            String kind) {

        public static final String KIND = "migrated-chat-v1";
    }

    /** 指标契约：回答里允许出现的指标名、单位、计算口径说明。 */
    public record MetricContract(String code, String label, String unit, String formula) {
    }

    /** 指标策略：超过阈值必须解释原因（来源包 MetricPolicy 等价物）。 */
    public record MetricPolicy(String metricCode, String action, double threshold) {
    }

    /** 预算：轮数、工具次数、单工具超时、总超时，全部来自配置快照。 */
    public record ToolBudget(int maxRounds, int maxToolCalls, long toolTimeoutMs, long totalTimeoutMs) {
    }

    /** 执行计划：路由产物 + 口径 + 契约 + 白名单 + 预算，一个请求只构造一次。 */
    public record RoutePlan(
            String planId,
            String sessionId,
            String requestId,
            Template template,
            QueryScope scope,
            List<MetricContract> contracts,
            List<MetricPolicy> policies,
            Set<ToolName> allowedTools,
            Set<String> requiredOutputs,
            ToolBudget budget,
            Map<String, Object> conditionRules,
            String version) {

        public boolean allows(ToolName tool) {
            return allowedTools != null && allowedTools.contains(tool);
        }
    }

    /** 工具观测：给模型的短文本 + 可回查的证据 ID。 */
    public record Observation(String tool, String text, List<String> reviewIds, List<String> metricKeys,
                              Map<String, Object> data) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tool", tool);
            m.put("text", text);
            m.put("reviewIds", reviewIds == null ? List.of() : reviewIds);
            m.put("metricKeys", metricKeys == null ? List.of() : metricKeys);
            m.put("data", data == null ? Map.of() : data);
            return m;
        }
    }

    /** 证据引用：只允许引用工具真正返回过的 reviewId / 指标键。 */
    public record FactRef(String type, String id, String label) {
    }

    /** 分析结果：门禁前的原始产物，门禁只做校验和裁剪，不重新算数。 */
    public record AnalysisResult(
            Status status,
            Map<String, Object> metrics,
            Map<String, Object> chart,
            List<Map<String, Object>> ranking,
            List<Map<String, Object>> evidence,
            List<Observation> observations,
            List<String> limitations,
            List<FactRef> factRefs,
            String answerText,
            String note) {

        public static AnalysisResult empty(String note) {
            return new AnalysisResult(Status.NO_DATA, Map.of(), Map.of(), List.of(), List.of(), List.of(),
                    List.of(), List.of(), "", note);
        }
    }

    /** 工具调用审计：按 requestId 可查到工具名、状态、耗时与失败原因。 */
    public record ToolCallRecord(String tool, String status, long elapsedMs, String reason,
                                 Map<String, Object> arguments, String dataSource) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tool", tool);
            m.put("status", status);
            m.put("elapsedMs", elapsedMs);
            m.put("reason", reason);
            m.put("arguments", arguments == null ? Map.of() : arguments);
            // 实际数据源（ES / 关系库）：排查「这次到底读的是哪一份数据」时先看这个字段
            m.put("dataSource", dataSource == null ? "RDB" : dataSource);
            return m;
        }
    }

    /** 逐项交付状态：门禁按产物记，不按整条答案记。 */
    public enum DeliverableStatus {
        /** 已取到并通过校验。 */
        DELIVERED,
        /** 取到了但只覆盖部分范围或缺分母。 */
        PARTIAL,
        /** 条件不成立，按规则跳过（不是失败）。 */
        SKIPPED,
        /** 条件未触发：前置查询没给出结论，原因工具不执行。 */
        NOT_TRIGGERED,
        /** 条件无法判定（缺基线 / 样本不足 / 前置失败）。 */
        UNKNOWN,
        /** 关键查询失败且没有可信结果。 */
        FAILED
    }

    /** 一项交付物：趋势、标签、证据、对比、结论等各记一条，页面据此只展示通过的部分。 */
    public record Deliverable(String name, String label, DeliverableStatus status, String reason,
                              Map<String, Object> detail) {

        public static Deliverable delivered(String name, String label, Map<String, Object> detail) {
            return new Deliverable(name, label, DeliverableStatus.DELIVERED, null, detail);
        }

        public static Deliverable of(String name, String label, DeliverableStatus status, String reason) {
            return new Deliverable(name, label, status, reason, Map.of());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("label", label);
            m.put("status", status == null ? null : status.name());
            m.put("reason", reason);
            m.put("detail", detail == null ? Map.of() : detail);
            return m;
        }
    }

    /** 条件判定三值：不做「猜真假」，判不了就 UNKNOWN。 */
    public enum ConditionVerdict {
        TRUE,
        FALSE,
        UNKNOWN
    }

    /** 条件任务：规则名 + 判定 + 依据，写进计划条件与交付记录。 */
    public record Condition(String rule, ConditionVerdict verdict, String reason) {

        public static Condition unknown(String rule, String reason) {
            return new Condition(rule, ConditionVerdict.UNKNOWN, reason);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rule", rule);
            m.put("verdict", verdict == null ? null : verdict.name());
            m.put("reason", reason);
            return m;
        }
    }

    /** 标签统计：同一标签同时给「占全部负面评论的比例」和「该标签下的差评率」，两个分母不混用。 */
    /**
     * 一个标签的两种口径。
     *
     * <p>{@code sharePct} = 负面条数 ÷ 同范围全部负面评论；{@code tagBadRate} = 负面条数 ÷ 该标签下全部评论。
     * 现有标签源只给负面评论打标签，导致分母常常等于分子（差评率 100%）；这种情况用
     * {@code tagOnlyNegative} 标出来，页面显示「仅命中负面评论」而不是一个假的 100%。
     */
    public record TagStat(String tagName, long negativeCount, long negativeTotal, double sharePct,
                          long tagTotal, double tagBadRate) {

        public boolean tagOnlyNegative() {
            return tagTotal > 0L && tagTotal <= negativeCount;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tagName", tagName);
            m.put("negativeCount", negativeCount);
            m.put("negativeTotal", negativeTotal);
            m.put("sharePct", sharePct);
            m.put("tagTotal", tagTotal);
            m.put("tagBadRate", tagBadRate);
            m.put("tagOnlyNegative", tagOnlyNegative());
            return m;
        }
    }
}
