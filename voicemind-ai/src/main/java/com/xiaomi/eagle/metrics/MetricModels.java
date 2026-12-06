package com.xiaomi.eagle.metrics;

import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;

import java.time.LocalDate;
import java.util.List;

/**
 * 指标内核的数据模型：一次 ES 聚合的原始计数 + 派生结果 + 图表分桶。
 *
 * <p>为什么把「计数」和「比率」分开存：比率必须由 Java 用同一份计数算出来，
 * 不能在 ES 里写 pipeline 聚合算（分母为零时 pipeline 会给出 0 或 NaN，
 * 两种都会被下游当成真实值）。Java 侧算比率才能显式返回 N/A。
 */
public final class MetricModels {

    private MetricModels() {
    }

    /** 单个指标值：值、状态、分子分母、原因一起给。 */
    public record MetricValue(MetricContract.MetricId metricId, Double value, Long count,
                              MetricStatus status, Long numerator, Long denominator, String reason) {

        public static MetricValue failed(MetricContract.MetricId id, String reason) {
            return new MetricValue(id, null, null, MetricStatus.FAILED, null, null, reason);
        }

        public static MetricValue unknown(MetricContract.MetricId id, String reason) {
            return new MetricValue(id, null, null, MetricStatus.UNKNOWN, null, null, reason);
        }
    }

    /**
     * 一次聚合的样本快照。
     *
     * @param taggedTotal        至少命中一个四级标签的评论数（标签覆盖率分母用 T）
     * @param watermarkEpochMillis 范围内最大 publishTime（连续水位）
     * @param resultVersion      本次结果版本（索引视图 + 计数指纹），证据与指标共用
     */
    public record MetricSnapshot(long total, long confirmed, long negative, long completeTagNegative,
                                 long tagHits, long taggedTotal, Long watermarkEpochMillis,
                                 QueryDataStatus dataStatus, List<String> reasons, String resultVersion,
                                 String dataVersion) {

        public MetricSnapshot {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public MetricSnapshot(long total, long confirmed, long negative, long completeTagNegative,
                              long tagHits, long taggedTotal, Long watermarkEpochMillis,
                              QueryDataStatus dataStatus, List<String> reasons, String resultVersion) {
            this(total, confirmed, negative, completeTagNegative, tagHits, taggedTotal,
                    watermarkEpochMillis, dataStatus, reasons, resultVersion, null);
        }

        /** 情感确认覆盖率；T=0 时为 null（不可除，不是 0%）。 */
        public Double sentimentCoverage() {
            return total <= 0 ? null : round4((double) confirmed / total);
        }

        /** 标签覆盖率；T=0 时为 null。 */
        public Double tagCoverage() {
            return total <= 0 ? null : round4((double) taggedTotal / total);
        }

        public static MetricSnapshot unavailable(QueryDataStatus status, List<String> reasons, String version) {
            return new MetricSnapshot(0, 0, 0, 0, 0, 0, null, status, reasons, version);
        }

        private static Double round4(double value) {
            return Math.round(value * 10000d) / 10000d;
        }
    }

    /**
     * 同一次 sentiment 聚合分出来的四项计数（正向/中性/负向 + 未确认）。
     *
     * @param unconfirmed T - C，只有 T、C 都可算出来时才非 null；null 表示不可算（不是 0）
     */
    public record SentimentCounts(long positive, long neutral, long negative, Long unconfirmed) {

        /** 已确认合计：不变量要求它等于 C。 */
        public long confirmedTotal() {
            return positive + neutral + negative;
        }

        /** 四项合计：不变量要求它等于 T；未确认不可算时为 null。 */
        public Long total() {
            return unconfirmed == null ? null : confirmedTotal() + unconfirmed;
        }
    }

    /** 日粒度分桶：缺失日期点三个计数都是 null（不造 0）。 */
    public record DayPoint(LocalDate date, Long total, Long confirmed, Long negative) {
    }

    public record PlatformBucket(String platform, long total, long negative) {
    }

    public record TagBucket(long tagId, String name, String path, long total, long negative) {
    }

    /** sku 维度分桶（同级多商品对比：范围本身可能包含一个系列下的多个 sku）。 */
    public record SkuBucket(String sku, long total, long negative) {
    }

    /** 指标计算的完整产物：值 + 分桶 + 平台/标签/sku 分布 + 状态。 */
    public record MetricComputation(QueryContext context,
                                    MetricSnapshot snapshot,
                                    List<MetricContract.MetricId> requested,
                                    List<MetricValue> values,
                                    List<DayPoint> points,
                                    List<PlatformBucket> platforms,
                                    List<TagBucket> tags,
                                    List<SkuBucket> skus,
                                    QueryDataStatus dataStatus,
                                    List<String> reasons) {

        public MetricComputation {
            requested = requested == null ? List.of() : List.copyOf(requested);
            values = values == null ? List.of() : List.copyOf(values);
            points = points == null ? List.of() : List.copyOf(points);
            platforms = platforms == null ? List.of() : List.copyOf(platforms);
            tags = tags == null ? List.of() : List.copyOf(tags);
            skus = skus == null ? List.of() : List.copyOf(skus);
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public MetricValue value(MetricContract.MetricId id) {
            return values.stream().filter(v -> v.metricId() == id).findFirst()
                    .orElse(MetricValue.unknown(id, "未请求该指标"));
        }

        public Double valueOf(MetricContract.MetricId id) {
            return value(id).value();
        }
    }
}
