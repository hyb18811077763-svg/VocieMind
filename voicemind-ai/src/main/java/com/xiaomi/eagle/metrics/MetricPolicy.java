package com.xiaomi.eagle.metrics;

import com.xiaomi.eagle.query.QueryDataStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 比较策略：把「已验收的指标 + 相邻等长上一周期 + 最低样本量 + 覆盖率阈值」
 * 变成三态结论 TRUE / FALSE / UNDETERMINED。
 *
 * <p>为什么不是布尔：
 * <ul>
 *   <li>{@code TRUE}：数据足够，且变化方向/幅度成立；</li>
 *   <li>{@code FALSE}：数据足够，但变化不成立（例如没有上升、或幅度小于最小可判差异）；</li>
 *   <li>{@code UNDETERMINED}：<b>数据不足</b>（样本量/覆盖率不够、分母为零、查询失败/未知）。
 *       这一态不能合并进 FALSE——「证明不了」和「证明不成立」是两件事。</li>
 * </ul>
 *
 * <p>阈值全部来自 {@link MetricsProperties}，其中三项标记 PENDING_VERIFY（未与业务确认）。
 */
@Component
public class MetricPolicy {

    public enum Direction {
        UP, DOWN, ANY
    }

    public enum Verdict {
        TRUE, FALSE, UNDETERMINED
    }

    /**
     * 策略输入：当前/上一周期的值 + 样本 + 覆盖率 + 两侧状态。
     *
     * <p>{@code previousSample} 必须单独给：只看本期样本会让「上期 0 条 vs 本期 30 条」
     * 判成成立的变化，而它其实没有基线。旧调用方仍可用 6 参构造（不校验上期样本）。
     */
    public record PolicyInput(MetricContract.MetricId metricId, Double current, Double previous,
                              long sample, Double coverage,
                              MetricStatus currentStatus, MetricStatus previousStatus,
                              Long previousSample) {

        public PolicyInput(MetricContract.MetricId metricId, Double current, Double previous,
                           long sample, Double coverage,
                           MetricStatus currentStatus, MetricStatus previousStatus) {
            this(metricId, current, previous, sample, coverage, currentStatus, previousStatus, null);
        }
    }

    public record PolicyVerdict(Verdict verdict, Double delta, List<String> reasons) {
        public PolicyVerdict {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public static PolicyVerdict undetermined(String reason) {
            return new PolicyVerdict(Verdict.UNDETERMINED, null, List.of(reason));
        }
    }

    private final MetricsProperties properties;

    public MetricPolicy(MetricsProperties properties) {
        this.properties = properties;
    }

    public String version() {
        return properties.getPolicyVersion();
    }

    public PolicyVerdict evaluate(PolicyInput input, Direction direction) {
        List<String> reasons = new ArrayList<>();
        if (input == null) {
            return PolicyVerdict.undetermined("缺少策略输入");
        }
        String label = input.metricId() == null ? "指标" : input.metricId().id();

        if (input.currentStatus() == MetricStatus.FAILED || input.previousStatus() == MetricStatus.FAILED) {
            return PolicyVerdict.undetermined(label + " 查询失败，不能比较");
        }
        if (input.currentStatus() == MetricStatus.UNKNOWN || input.previousStatus() == MetricStatus.UNKNOWN) {
            return PolicyVerdict.undetermined(label + " 数据缺失/未覆盖，结论未知");
        }
        if (input.currentStatus() == MetricStatus.N_A || input.previousStatus() == MetricStatus.N_A) {
            return PolicyVerdict.undetermined(label + " 分母为零（N/A），不可比较");
        }
        if (input.current() == null || input.previous() == null) {
            return PolicyVerdict.undetermined(label + " 缺少当前或上一周期取值");
        }
        if (input.previousSample() != null && input.previousSample() == 0L) {
            return PolicyVerdict.undetermined(label + " 上一周期没有有效评论（样本 0），没有比较基线");
        }
        if (input.previousSample() != null && input.previousSample() < properties.getMinSample()) {
            return PolicyVerdict.undetermined(label + " 上一周期样本量 " + input.previousSample()
                    + " < 最低样本 " + properties.getMinSample() + "（PENDING_VERIFY）");
        }
        if (input.sample() < properties.getMinSample()) {
            return PolicyVerdict.undetermined(label + " 样本量 " + input.sample() + " < 最低样本 "
                    + properties.getMinSample() + "（PENDING_VERIFY）");
        }
        if (input.coverage() == null || input.coverage() < properties.getCoverageThreshold()) {
            return PolicyVerdict.undetermined(label + " 覆盖率 "
                    + (input.coverage() == null ? "未知" : input.coverage())
                    + " < 阈值 " + properties.getCoverageThreshold() + "（PENDING_VERIFY）");
        }

        double delta = round2(input.current() - input.previous());
        double threshold = properties.getMinDelta();
        boolean holds = switch (direction == null ? Direction.ANY : direction) {
            case UP -> delta >= threshold;
            case DOWN -> -delta >= threshold;
            case ANY -> Math.abs(delta) >= threshold;
        };
        reasons.add(label + " 当前 " + input.current() + " / 上一周期 " + input.previous()
                + "，变化 " + delta + "（阈值 " + threshold + "，PENDING_VERIFY）");
        if (!holds && direction == Direction.UP) {
            reasons.add("未达到最小上升幅度");
        } else if (!holds && direction == Direction.DOWN) {
            reasons.add("未达到最小下降幅度");
        } else if (!holds) {
            reasons.add("变化幅度小于最小可判差异");
        }
        return new PolicyVerdict(holds ? Verdict.TRUE : Verdict.FALSE, delta, reasons);
    }

    /** 便捷入口：直接用一次计算的结果判「是否上升」。 */
    public PolicyVerdict evaluateRise(MetricModels.MetricComputation current,
                                      MetricModels.MetricComputation previous,
                                      MetricContract.MetricId id) {
        MetricModels.MetricValue now = current.value(id);
        MetricModels.MetricValue before = previous.value(id);
        double coverage = current.snapshot().sentimentCoverage() == null
                ? 0d : current.snapshot().sentimentCoverage();
        return evaluate(new PolicyInput(id, now.value(), before.value(), current.snapshot().total(),
                coverage, now.status(), before.status(), previous.snapshot().total()), Direction.UP);
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
