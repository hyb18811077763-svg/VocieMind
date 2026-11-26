package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Condition;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ConditionVerdict;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 条件任务判定：由 Java 根据两期同口径指标、样本量和指标策略判断，模型不参与。
 *
 * <p>为什么要 Java 判：「如果恶化再查原因」里的「恶化」是数据事实，模型既可能读错方向，
 * 也可能为了凑答案硬说恶化。这里只认 {@code compare_periods} 真正返回的两期指标。
 *
 * <p>三值语义：
 * <ul>
 *   <li>TRUE：本期差评率高于对比期且两期样本都够，放行原因工具；</li>
 *   <li>FALSE：没有恶化，原因工具不执行，记 {@code SKIPPED}，趋势通过即可整体完成；</li>
 *   <li>UNKNOWN：缺基线、样本不足或前置查询失败，原因工具不执行并说明缺什么。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class MigratedConditionEvaluator {

    /** 判定规则名，写进计划与交付记录。 */
    public static final String RULE = "bad_rate_worsened";

    /** 允许的比率上升幅度（百分点）：小于它视为持平，不触发原因分析。 */
    private static final double DELTA_THRESHOLD = 0.2d;

    private final MigratedChatProperties properties;

    public Condition evaluateReason(RoutePlan plan, MigratedToolResultStore store) {
        if (plan == null || store == null) {
            return Condition.unknown(RULE, "缺少计划或取数结果");
        }
        Object raw = store.metricDetail().get("comparison");
        if (!(raw instanceof Map<?, ?> comparison)) {
            return Condition.unknown(RULE, "没有取到两期对比数据，无法判断是否恶化");
        }
        if (Boolean.TRUE.equals(comparison.get("baselineEmpty"))) {
            return Condition.unknown(RULE, "对比期没有评论数据，无法判断是否恶化");
        }
        Double delta = number(comparison.get("badRateDelta"));
        if (delta == null) {
            return Condition.unknown(RULE, "对比期缺差评率，无法判断是否恶化");
        }
        long currentTotal = longOf(nested(comparison.get("current"), "totalComments"));
        long baselineTotal = longOf(nested(comparison.get("baseline"), "totalComments"));
        int minSample = Math.max(1, properties.getConditionMinSample());
        if (currentTotal < minSample || baselineTotal < minSample) {
            return Condition.unknown(RULE, "两期样本量不足（本期 " + currentTotal + " 条、对比期 "
                    + baselineTotal + " 条，至少各 " + minSample + " 条）");
        }
        if (delta > DELTA_THRESHOLD) {
            return new Condition(RULE, ConditionVerdict.TRUE,
                    "本期差评率比对比期高 " + round(delta) + " 个百分点，触发原因分析");
        }
        return new Condition(RULE, ConditionVerdict.FALSE,
                "本期差评率没有上升（差值 " + round(delta) + " 个百分点），不触发原因分析");
    }

    private Object nested(Object node, String key) {
        return node instanceof Map<?, ?> map ? map.get(key) : null;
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

    private long longOf(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private double round(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
