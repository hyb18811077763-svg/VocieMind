package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 工具门禁：模型给的参数在进业务查询之前先过这一层。
 *
 * <p>来源包 {@code ToolGate} 的等价实现。校验顺序固定：
 * 白名单 → 参数白名单（只留模型真的可以决定的字段） → 日期一致性 → 计划口径注入。
 * 顺序不能换：先注入口径会把「模型传了越界日期」悄悄改成合法值，审计里就看不出模型越界过。
 *
 * <p>日期策略（验收文档 ①）：与计划一致才放行，早一天、晚一天都返回 {@code DATE_OUT_OF_PLAN}，
 * 不做「夹到边界内」的宽容处理——宽容等于让模型偷偷改口径。比较工具用计划里专属的两段窗口。
 *
 * <p>这里只做参数变换，不取数、不写库，方便单测直接断言拒绝码。
 */
@Component
@RequiredArgsConstructor
public class MigratedToolGate {

    private final MigratedChatProperties properties;

    /** 模型可以显式决定的字段；其余字段（商品、品类、情感、口径）一律以计划为准。 */
    private static final Map<ToolName, Set<String>> MODEL_ARGS = Map.of(
            ToolName.SEARCH_REVIEWS, Set.of("keyword", "sentiment", "startDate", "endDate", "limit"),
            ToolName.SUMMARIZE_METRICS, Set.of("startDate", "endDate"),
            ToolName.GET_TREND, Set.of("startDate", "endDate", "granularity"),
            ToolName.COMPARE_PERIODS, Set.of("currentStart", "currentEnd", "baselineStart", "baselineEnd"),
            ToolName.TAG_BREAKDOWN, Set.of("startDate", "endDate", "limit"),
            ToolName.PRODUCT_RANKING, Set.of("startDate", "endDate", "limit"),
            ToolName.REVIEW_DETAIL, Set.of("reviewId"),
            ToolName.FINALIZE_ANSWER, Set.of("answer", "key_findings", "limitations",
                    "evidence_review_ids", "status"));

    public Map<String, Object> normalize(ToolName tool, Map<String, Object> raw, RoutePlan plan) {
        if (tool == null) {
            throw new MigratedToolException("UNKNOWN_TOOL", "未知工具");
        }
        if (plan == null || !plan.allows(tool)) {
            throw new MigratedToolException("TOOL_NOT_ALLOWED",
                    "本轮不允许调用工具 " + tool.wireName());
        }
        Map<String, Object> incoming = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((k, v) -> {
                if (v != null && StringUtils.hasText(String.valueOf(v))) {
                    incoming.put(k, v);
                }
            });
        }
        Set<String> allowed = MODEL_ARGS.getOrDefault(tool, Set.of());
        Map<String, Object> args = new LinkedHashMap<>();
        incoming.forEach((k, v) -> {
            if (allowed.contains(k)) {
                args.put(k, v);
            }
        });
        QueryScope scope = plan.scope();
        if (scope.start() == null || scope.end() == null) {
            throw new MigratedToolException("PLAN_WINDOW_MISSING", "计划缺少时间窗，不能取数");
        }

        // 1. 日期一致性：只接受与计划完全相同的日期；比较工具额外接受计划里的对比窗。
        checkDate(args, "startDate", scope.start());
        checkDate(args, "endDate", scope.end());
        checkDate(args, "date", null);
        checkDate(args, "currentStart", scope.start());
        checkDate(args, "currentEnd", scope.end());
        checkDate(args, "baselineStart", scope.compareStart());
        checkDate(args, "baselineEnd", scope.compareEnd());

        // 2. 计划口径注入：日期一律覆盖成计划值，模型传不传都一样。
        if (tool == ToolName.COMPARE_PERIODS) {
            if (scope.compareStart() == null || scope.compareEnd() == null) {
                throw new MigratedToolException("MISSING_BASELINE", "本轮计划没有对比期");
            }
            args.put("currentStart", scope.start().toString());
            args.put("currentEnd", scope.end().toString());
            args.put("baselineStart", scope.compareStart().toString());
            args.put("baselineEnd", scope.compareEnd().toString());
        } else if (tool != ToolName.REVIEW_DETAIL && tool != ToolName.FINALIZE_ANSWER) {
            args.put("startDate", scope.start().toString());
            args.put("endDate", scope.end().toString());
        }

        if (args.containsKey("granularity")) {
            String value = String.valueOf(args.get("granularity"));
            args.put("granularity", switch (value.toLowerCase()) {
                case "week", "周" -> "week";
                case "month", "月" -> "month";
                default -> "day";
            });
        }
        if (args.containsKey("limit")) {
            int limit = parseInt(args.get("limit"), properties.getMaxReviewRows());
            args.put("limit", Math.max(1, Math.min(limit, limitCap(tool))));
        }
        if (args.containsKey("sentiment")) {
            Integer sentiment = sentimentOf(args.get("sentiment"));
            if (sentiment == null) {
                args.remove("sentiment");
            } else {
                args.put("sentiment", sentiment);
            }
        }

        // 3. 口径注入：商品/品类/情感只认计划里的值，模型自己传的一律覆盖。
        if (scope.sku() != null) {
            args.put("sku", scope.sku());
        }
        if (scope.categoryName() != null) {
            args.put("category", scope.categoryName());
        }
        if (scope.keyword() != null && !args.containsKey("keyword")) {
            args.put("keyword", scope.keyword());
        }
        if (scope.sentiment() != null) {
            args.put("sentiment", scope.sentiment());
        }
        if (scope.productId() != null) {
            args.put("productId", scope.productId());
        }
        return args;
    }

    /**
     * @param expected 计划里的唯一合法值；为 null 表示该字段没有固定值（{@code date}），只做区间校验
     */
    private void checkDate(Map<String, Object> args, String field, LocalDate expected) {
        if (!args.containsKey(field)) {
            return;
        }
        LocalDate actual = parseDate(args.get(field));
        if (actual == null) {
            throw new MigratedToolException("INVALID_ARGUMENT", field + " 不是合法日期");
        }
        if (expected == null) {
            args.put(field, actual.toString());
            return;
        }
        if (!expected.equals(actual)) {
            throw new MigratedToolException("DATE_OUT_OF_PLAN",
                    field + "=" + actual + " 与计划口径 " + expected + " 不一致");
        }
        args.put(field, actual.toString());
    }

    private int limitCap(ToolName tool) {
        return switch (tool) {
            case PRODUCT_RANKING -> properties.getMaxRankingRows();
            case TAG_BREAKDOWN -> properties.getMaxTagBuckets();
            case GET_TREND -> properties.getMaxTrendPoints();
            case REVIEW_DETAIL -> 1;
            default -> properties.getMaxReviewRows();
        };
    }

    LocalDate parseDate(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof LocalDate date) {
            return date;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) {
            return null;
        }
        text = text.length() > 10 ? text.substring(0, 10) : text;
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private Integer sentimentOf(Object value) {
        String text = value == null ? "" : String.valueOf(value).trim().toLowerCase();
        if (!StringUtils.hasText(text)) {
            return null;
        }
        if (text.matches("-?\\d+")) {
            return Integer.parseInt(text);
        }
        return switch (text) {
            case "negative", "bad", "差评", "负向" -> -1;
            case "positive", "good", "好评", "正向" -> 1;
            case "neutral", "中评" -> 0;
            default -> null;
        };
    }

    private int parseInt(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        String text = value == null ? "" : String.valueOf(value).trim();
        if (!StringUtils.hasText(text)) {
            return fallback;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 审计用：本工具允许模型决定的字段，写进提示词时也按这个清单说明。 */
    public Set<String> modelArgs(ToolName tool) {
        return new LinkedHashSet<>(MODEL_ARGS.getOrDefault(tool, Set.of()));
    }
}
