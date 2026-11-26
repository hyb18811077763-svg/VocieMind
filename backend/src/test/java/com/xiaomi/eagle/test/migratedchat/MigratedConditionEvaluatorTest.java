package com.xiaomi.eagle.test.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Condition;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ConditionVerdict;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolBudget;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatProperties;
import com.xiaomi.eagle.ai.migratedchat.MigratedConditionEvaluator;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolResultStore;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 条件判定：三值语义只在 Java 里判，模型不参与。
 *
 * <p>「未恶化」和「判不了」是两件事：前者记 SKIPPED 并且趋势通过就算完成，
 * 后者必须说清缺什么（基线/样本/前置失败），不能悄悄当成「没恶化」。
 */
class MigratedConditionEvaluatorTest {

    private final MigratedChatProperties properties = new MigratedChatProperties();
    private final MigratedConditionEvaluator evaluator = new MigratedConditionEvaluator(properties);

    private RoutePlan plan() {
        QueryScope scope = new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L, null, null,
                LocalDate.of(2026, 11, 13), LocalDate.of(2026, 11, 19),
                LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 12), "day");
        return new RoutePlan("plan-1", "session-1", "req-1", Template.TREND_THEN_REASONS, scope,
                List.of(), List.of(),
                Set.of(ToolName.COMPARE_PERIODS, ToolName.GET_TREND, ToolName.TAG_BREAKDOWN),
                Set.of("chart", "tags"), new ToolBudget(5, 6, 4000L, 16000L),
                Map.of("reasonMode", "CONDITIONAL"), "v1");
    }

    private MigratedToolResultStore store(double delta, long currentTotal, long baselineTotal,
                                          boolean baselineEmpty) {
        MigratedToolResultStore store = new MigratedToolResultStore();
        Map<String, Object> current = new LinkedHashMap<>();
        current.put("totalComments", currentTotal);
        current.put("badRate", 31.42d);
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("totalComments", baselineTotal);
        baseline.put("badRate", 13.66d);
        Map<String, Object> comparison = new LinkedHashMap<>();
        comparison.put("current", current);
        comparison.put("baseline", baseline);
        comparison.put("badRateDelta", delta);
        comparison.put("baselineEmpty", baselineEmpty);
        store.putMetrics(Map.of("badRate", 31.42d), Map.of("comparison", comparison));
        return store;
    }

    @Test
    void trueWhenBadRateRoseWithEnoughSamples() {
        Condition condition = evaluator.evaluateReason(plan(), store(17.76d, 130L, 131L, false));
        assertEquals(ConditionVerdict.TRUE, condition.verdict());
        assertEquals(MigratedConditionEvaluator.RULE, condition.rule());
        assertTrue(condition.reason().contains("触发原因分析"));
    }

    @Test
    void falseWhenRateIsFlatOrBetter() {
        assertEquals(ConditionVerdict.FALSE,
                evaluator.evaluateReason(plan(), store(0.1d, 130L, 131L, false)).verdict());
        assertEquals(ConditionVerdict.FALSE,
                evaluator.evaluateReason(plan(), store(-5.0d, 130L, 131L, false)).verdict());
    }

    @Test
    void unknownWhenSamplesTooSmall() {
        properties.setConditionMinSample(20);
        Condition condition = evaluator.evaluateReason(plan(), store(40.0d, 12L, 131L, false));
        assertEquals(ConditionVerdict.UNKNOWN, condition.verdict());
        assertTrue(condition.reason().contains("样本量不足"));
    }

    @Test
    void unknownWhenBaselineMissing() {
        Condition condition = evaluator.evaluateReason(plan(), store(0.0d, 130L, 0L, true));
        assertEquals(ConditionVerdict.UNKNOWN, condition.verdict());
        assertTrue(condition.reason().contains("对比期没有评论数据"));
    }

    @Test
    void unknownWhenComparisonNeverRan() {
        Condition condition = evaluator.evaluateReason(plan(), new MigratedToolResultStore());
        assertEquals(ConditionVerdict.UNKNOWN, condition.verdict());
        assertTrue(condition.reason().contains("没有取到两期对比数据"));
    }
}
