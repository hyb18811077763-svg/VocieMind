package com.xiaomi.eagle.test.query;

import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 比较策略三态：TRUE / FALSE / UNDETERMINED。
 *
 * <p>核心断言是「证明不了 ≠ 证明不成立」：样本不足、覆盖率不足、分母为零、
 * 查询失败都必须落在 UNDETERMINED，而不是被合并成 FALSE。
 */
class MetricPolicyTest {

    private MetricsProperties properties;
    private MetricPolicy policy;

    @BeforeEach
    void setUp() {
        properties = new MetricsProperties();
        properties.setMinSample(20);
        properties.setCoverageThreshold(0.6);
        properties.setMinDelta(2.0);
        policy = new MetricPolicy(properties);
    }

    @Test
    @DisplayName("样本与覆盖率足够、涨幅达标 → TRUE")
    void holdsWhenDataIsSufficient() {
        MetricPolicy.PolicyVerdict verdict = policy.evaluate(input(20.0, 10.0, 100, 0.8,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.UP);

        assertEquals(MetricPolicy.Verdict.TRUE, verdict.verdict());
        assertEquals(10.0, verdict.delta(), 0.0001);
    }

    @Test
    @DisplayName("数据足够但变化小于最小可判差异 → FALSE")
    void refutesWhenDeltaTooSmall() {
        MetricPolicy.PolicyVerdict verdict = policy.evaluate(input(10.5, 10.0, 100, 0.8,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.UP);

        assertEquals(MetricPolicy.Verdict.FALSE, verdict.verdict());
        assertTrue(verdict.reasons().stream().anyMatch(r -> r.contains("最小上升幅度")));
    }

    @Test
    @DisplayName("下降方向：跌够阈值 → TRUE；涨幅不算下降")
    void respectsDirection() {
        assertEquals(MetricPolicy.Verdict.TRUE, policy.evaluate(input(10.0, 20.0, 100, 0.8,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.DOWN).verdict());
        assertEquals(MetricPolicy.Verdict.FALSE, policy.evaluate(input(20.0, 10.0, 100, 0.8,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.DOWN).verdict());
    }

    @Test
    @DisplayName("样本量不足 → UNDETERMINED（不是 FALSE）")
    void undeterminedWhenSampleTooSmall() {
        MetricPolicy.PolicyVerdict verdict = policy.evaluate(input(30.0, 10.0, 5, 0.9,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.UP);

        assertEquals(MetricPolicy.Verdict.UNDETERMINED, verdict.verdict());
        assertTrue(verdict.reasons().get(0).contains("样本量"));
    }

    @Test
    @DisplayName("覆盖率不足或未知 → UNDETERMINED")
    void undeterminedWhenCoverageLow() {
        assertEquals(MetricPolicy.Verdict.UNDETERMINED, policy.evaluate(input(30.0, 10.0, 500, 0.2,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.UP).verdict());
        assertEquals(MetricPolicy.Verdict.UNDETERMINED, policy.evaluate(input(30.0, 10.0, 500, null,
                MetricStatus.OK, MetricStatus.OK), MetricPolicy.Direction.UP).verdict());
    }

    @Test
    @DisplayName("分母为零（N/A）→ UNDETERMINED，不可比较")
    void undeterminedWhenNotApplicable() {
        MetricPolicy.PolicyVerdict verdict = policy.evaluate(input(null, 12.0, 500, 0.9,
                MetricStatus.N_A, MetricStatus.OK), MetricPolicy.Direction.UP);

        assertEquals(MetricPolicy.Verdict.UNDETERMINED, verdict.verdict());
        assertTrue(verdict.reasons().get(0).contains("N/A"));
    }

    @Test
    @DisplayName("查询失败 / 数据缺失 → UNDETERMINED，不当成「没上升」")
    void undeterminedOnFailureOrMissing() {
        assertEquals(MetricPolicy.Verdict.UNDETERMINED, policy.evaluate(input(null, 12.0, 500, 0.9,
                MetricStatus.FAILED, MetricStatus.OK), MetricPolicy.Direction.UP).verdict());
        assertEquals(MetricPolicy.Verdict.UNDETERMINED, policy.evaluate(input(12.0, null, 500, 0.9,
                MetricStatus.OK, MetricStatus.UNKNOWN), MetricPolicy.Direction.UP).verdict());
    }

    @Test
    @DisplayName("evaluateRise 直接吃一次计算的两份结果，风险专题复用同一策略")
    void evaluateRiseUsesSamePolicy() {
        MetricPolicy.PolicyVerdict verdict = policy.evaluateRise(
                computation(25.0, 100, 0.9), computation(10.0, 100, 0.9),
                MetricContract.MetricId.RATIO_N_T);

        assertEquals(MetricPolicy.Verdict.TRUE, verdict.verdict());
    }

    // ------------------------------------------------------------------ 夹具

    private MetricPolicy.PolicyInput input(Double current, Double previous, long sample, Double coverage,
                                           MetricStatus currentStatus, MetricStatus previousStatus) {
        return new MetricPolicy.PolicyInput(MetricContract.MetricId.RATIO_N_T, current, previous, sample, coverage,
                currentStatus, previousStatus);
    }

    private MetricModels.MetricComputation computation(double ratio, long total, double coverage) {
        QueryScope scope = new QueryScope("ds:美妆:official", List.of("7001"), List.of(),
                new QueryTimeRange(LocalDateTime.of(2026, 11, 18, 0, 0),
                        LocalDateTime.of(2026, 11, 25, 0, 0)));
        QueryContext context = new QueryContext("req-1", scope, MetricContract.VERSION, "metric-policy-v1",
                new com.xiaomi.eagle.query.QueryBudget(92, 200, 4, 2, 1000, 500, "1m"),
                new com.xiaomi.eagle.query.SearchView("p", "a", true,
                        List.of(java.time.YearMonth.of(2026, 11)), List.of("p-202611"), List.of()),
                LocalDateTime.of(2026, 11, 25, 9, 0));
        long confirmed = Math.round(total * coverage);
        long negative = Math.round(confirmed * ratio / 100d);
        MetricModels.MetricSnapshot snapshot = new MetricModels.MetricSnapshot(total, confirmed, negative, negative,
                0, confirmed, 1764000000000L, QueryDataStatus.OK, List.of(), "l6-1");
        MetricModels.MetricValue value = new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_T, ratio, null,
                MetricStatus.OK, negative, total, null);
        return new MetricModels.MetricComputation(context, snapshot, List.of(MetricContract.MetricId.RATIO_N_T),
                List.of(value), List.of(), List.of(), List.of(), List.of(), QueryDataStatus.OK, List.of());
    }
}
