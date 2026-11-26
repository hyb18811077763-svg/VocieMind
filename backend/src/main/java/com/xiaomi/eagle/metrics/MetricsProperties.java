package com.xiaomi.eagle.metrics;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 指标比较策略配置（{@code eagle.metrics.*}）。
 *
 * <p><b>PENDING_VERIFY</b>：以下三个阈值都还没和业务确认过，先留配置并显式标注：
 * <ul>
 *   <li>{@code min-sample}：低于它一律 UNDETERMINED（大样本阈值，避免 3 条评论判「风险上升」）；</li>
 *   <li>{@code coverage-threshold}：情感确认覆盖率低于它一律 UNDETERMINED（口径不完整时比较没意义）；</li>
 *   <li>{@code min-delta}：变化幅度小于它判 FALSE（比率单位=百分点，计数单位=条）。</li>
 * </ul>
 * 改阈值不会改历史结论：policyVersion 会写进 {@code report_run} / 接口返回体。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.metrics")
public class MetricsProperties {

    /** PENDING_VERIFY：最低样本量（评论条数）。 */
    private long minSample = 20;

    /** PENDING_VERIFY：情感确认覆盖率下限（0~1）。 */
    private double coverageThreshold = 0.6;

    /** PENDING_VERIFY：最小可判变化（比率=百分点，计数=条）。 */
    private double minDelta = 2.0;

    /** 策略版本：随阈值一起冻结，便于追溯「当时按哪版策略判的」。 */
    private String policyVersion = "metric-policy-v1";

    /** 质量专题取前 N 个问题标签。 */
    private int tagTopLimit = 5;

    /** 趋势最长天数（与查询预算一致，防止 1200 桶的 date_histogram 打爆）。 */
    private int trendMaxDays = 92;

    /** 质量 TopN 标签分布最多取多少个桶（多取一些再在 Java 侧筛）。 */
    private int tagBucketLimit = 50;
}
