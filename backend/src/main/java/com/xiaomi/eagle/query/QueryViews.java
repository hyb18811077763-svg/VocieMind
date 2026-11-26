package com.xiaomi.eagle.query;

import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricPolicy;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * L6 只读接口的返回结构（看板 / AI / 报告共用）。
 *
 * <p>原则：<b>值、状态、分母、口径版本</b> 一起返回。只给一个数字等于把
 * 「不可除」「数据缺失」「查询失败」都糊成 0，下游一定会误读。
 */
public final class QueryViews {

    private QueryViews() {
    }

    public record ScopeView(List<String> skus, List<String> platforms,
                            LocalDateTime fromInclusive, LocalDateTime toExclusive,
                            long days, String timezone) {
    }

    public record ResolutionView(String status, String matchedBy, List<ProductResolution.SkuView> products,
                                 List<ProductResolution.Candidate> candidates, String reason) {
        public static ResolutionView of(ProductResolution resolution) {
            return new ResolutionView(resolution.status().name(), resolution.matchedBy().name(),
                    resolution.skus(), resolution.candidates(), resolution.reason());
        }
    }

    public record IndexView(boolean monthly, List<String> targets, List<String> missingIndices,
                            List<String> months, String expression) {
        public static IndexView of(SearchView view) {
            return new IndexView(view.monthly(), view.targets(), view.missingIndices(),
                    view.months().stream().map(Object::toString).toList(), view.targetExpression());
        }
    }

    /** 覆盖率：情感确认率与标签覆盖率都必须给出，否则「负面率」会被当成全量口径。 */
    public record CoverageView(long total, long confirmed, long tagged,
                               Double sentimentCoverage, Double tagCoverage) {
    }

    /** 样本与原始计数：趋势/比率都能从这里复核，避免只信一个比率。 */
    public record SampleView(long total, long confirmed, long negative, long completeTagNegative,
                             long tagHits, Long totalAllSources, String watermark, String resultVersion) {
    }

    public record MetricView(String metricId, String name, String kind, Double value, Long count,
                             String status, Long numerator, Long denominator, String reason) {
    }

    /** 图表分桶：缺失日期点用 null，不造 0（0 会被画成「真实下降」）。 */
    public record PointView(String bucket, Long total, Long confirmed, Long negative,
                            Double negativeRate, String status) {
    }

    public record ComparisonView(String metricId, Double current, Double previous, Double delta,
                                 String verdict, List<String> reasons) {
        public static ComparisonView of(MetricContract.MetricId id, Double current, Double previous,
                                        MetricPolicy.PolicyVerdict verdict) {
            return new ComparisonView(id.id(), current, previous, verdict.delta(), verdict.verdict().name(),
                    verdict.reasons());
        }
    }

    public record VersionsView(String metricContract, String policy) {
    }

    public record MetricsResponse(String requestId, String datasetKey, ScopeView scope, ResolutionView resolution,
                                  String dataStatus, List<String> dataStatusReasons, IndexView indexView,
                                  VersionsView versions, CoverageView coverage, SampleView sample,
                                  List<MetricView> metrics, List<ComparisonView> comparison,
                                  List<PointView> points) {
    }

    // ------------------------------------------------------------------ 证据

    public record EvidenceTagView(long tagId, String name, int level, String polarity, String path) {
    }

    public record EvidenceItemView(long commentId, String officialKey, Long resultVersion, String sku,
                                   String platform, String sentimentLabel, Integer sentiment,
                                   LocalDateTime publishTime, String content, List<EvidenceTagView> tags,
                                   List<Long> hitTagIds) {
    }

    public record EvidenceResponse(String requestId, String datasetKey, ScopeView scope, ResolutionView resolution,
                                   String dataStatus, List<String> dataStatusReasons, IndexView indexView,
                                   VersionsView versions, String resultVersion, long total, int page, int size,
                                   List<EvidenceItemView> items) {
    }

    // ------------------------------------------------------------------ 八项专题

    /**
     * 首排核心卡：原四项（T / N / N÷T / C÷T）字段名与含义保持不变，只在末尾追加 PSI 一族字段，
     * 旧调用方按位置读也仍然拿到原来的五个值。
     *
     * <p>PSI 一族三态要分开传：{@code psi=null + psiStatus=ZERO} 是「P+N=0，N/A」，
     * {@code psi=null + psiStatus=UNKNOWN/FAILED} 是「算不出来」，{@code psi=0.0 + OK} 是
     * 「正负完全对峙」——前端必须按 {@code psiStatus} 分支，不能只看 psi 是不是 0。
     * {@code psiPositive/psiNegative} 是实际参与计算的 P/N（同时可用于证明与情感分布同源），
     * {@code resultVersion} 与情感分布、趋势、证据共用同一个版本号。
     */
    public record CoreView(long total, long negative, long confirmed, Double negativeRate,
                           Double confirmedShare, Double psi, String psiStatus, String psiReason,
                           String psiFormula, Long psiPositive, Long psiNegative, String resultVersion) {
    }

    public record TrendView(List<PointView> points, String granularity, LocalDateTime watermark) {
    }

    /**
     * 双口径情感：sentiment 字段口径（正向/中性/负向/未确认，与问答同一份聚合）vs 标签极性口径。
     *
     * <p>计数用 {@code Long}：分布不可算时为 null（前端显示「—」），不写 0 冒充「确实没有」。
     * {@code status} 与问答的 {@code sentimentDistribution.status} 同义：OK / ZERO / MISSING。
     * 旧字段名（confirmedPositive / confirmedNegative / unconfirmed）保持不变，值与新口径同源。
     */
    public record SentimentView(Long confirmedPositive, Long neutral, Long confirmedNegative, Long unconfirmed,
                                Double unconfirmedRatio, long tagPositive, long tagNegative, String note,
                                String status) {
    }

    /**
     * 问题标签：本期四个值保持原位置，末尾追加两期对比字段（旧调用方按位置读不受影响）。
     *
     * <p>{@code previousTotal/previousNegative} 为 null 表示「上期没有该标签的桶」，
     * 只有当两期标签分布是同一次聚合（同一标签树版本）时才能把它当成 0；跨版本或缺桶时必须给 null。
     */
    public record IssueView(long tagId, String name, String path, long total, long negative,
                            Double negativeRatio, List<PointView> trend,
                            Long previousTotal, Long previousNegative, Double previousNegativeRate,
                            Long totalDelta, Long negativeDelta) {
    }

    public record QualityView(Double tagCoverage, List<IssueView> topIssues) {
    }

    /** 平台对比：本期三项在前，末尾追加上期与差值；没有可比基准时 previous* 为 null、compareStatus 说明原因。 */
    public record PlatformView(String platform, long total, long negative, Double negativeRate, Double contribution,
                               Long previousTotal, Long previousNegative, Double previousNegativeRate,
                               Double negativeRateDelta, String compareStatus) {
    }

    public record PeerView(String sku, Long total, Long negative, Double negativeRate, boolean historical) {
    }

    /**
     * 商品表现排行的一行（全局范围专用）。
     *
     * <p>{@code negativeDelta} 只有在两期都有该 sku 的桶、且两期样本量都够时才给数；
     * 否则为 null 并用 {@code compareStatus} 说明原因——「上期没有这个商品」不能当成「负面 0 条」。
     * {@code total} 是本期样本量，排行必须能看见样本，否则 1 条的 sku 会被排到第一位。
     */
    public record RankingRowView(String sku, Long total, Long negative, Double negativeRate,
                                 Long totalBefore, Long negativeBefore, Long negativeDelta,
                                 String compareStatus) {
    }

    /**
     * 商品表现排行（仅全部商品模式返回）。
     *
     * <p>{@code mode=DELTA}：按可比较的负面增量降序（真能说「这几个商品把负面拉上去了」）；
     * {@code mode=CURRENT_ONLY}：没有任何可比较的上期，只能按本期负面量排序，必须显式告知。
     * {@code truncated=true} 表示 ES 的 sku 桶到达聚合上限（terms size），排行可能漏商品。
     */
    public record ProductRankingView(String mode, boolean truncated, String note, List<RankingRowView> rows) {
        public ProductRankingView {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public record RiskView(long pendingCount, List<?> recentRecords, String source) {
    }

    public record ReadinessView(String state, String revision, String checkedAt, boolean comparisonEligible,
                                String comparisonVerdict, List<String> reasons, Double coverage,
                                LocalDateTime watermark, long continuousDays) {
    }

    /**
     * 上期基线：紧邻的等长自然日区间（{@link QueryTimeRange#previousPeriod()}）。
     *
     * <p>比率与 PSI 缺值一律 null + status/reasons 说明，绝不用 0 顶替「上期没有数据」；
     * 两期共用同一数据集、商品、平台、口径与策略版本。
     */
    public record BaselineView(String from, String to, long days, Long total, Long negative,
                               Double negativeRate, Double psi, String psiStatus,
                               String status, List<String> reasons) {
        public BaselineView {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /**
     * 单指标两期变化：{@code delta = current - previous}，比率单位是百分点（pp），计数单位是条。
     * {@code verdict} 直接取 {@link MetricPolicy.PolicyVerdict}：TRUE/FALSE/UNDETERMINED，
     * 「证明不了」不能当成「没变化」。
     */
    public record DeltaView(String metricId, String label, Double current, Double previous, Double delta,
                            String unit, String direction, String verdict, long sample, List<String> reasons) {
        public DeltaView {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /**
     * 重点变化：只放策略判定为 TRUE 的项（空数组＝没有达到阈值的变化，不是「没有变化」）。
     * {@code driver} 只在同一标签版本、同一商品范围下有能力做分类增量时才填。
     */
    public record ChangeView(String metricId, String label, String direction, Double current, Double previous,
                             Double delta, String unit, long sample, String driver, List<String> reasons) {
        public ChangeView {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /**
     * 八项专题总包：原有字段顺序不变，末尾追加范围模式与商品表现排行（旧调用方按位置读不受影响）。
     *
     * <p>{@code scopeMode} 取 {@code SINGLE_PRODUCT} / {@code ALL_PRODUCTS}：
     * 前端据此决定第二块是「同类商品对比」还是「商品表现排行」，
     * 也用来在风险摘要与下钻入口上标清实际适用范围。
     */
    public record TopicBundle(String requestId, String datasetKey, ScopeView scope, ResolutionView resolution,
                              String dataStatus, List<String> dataStatusReasons, IndexView indexView,
                              VersionsView versions, CoreView core, TrendView trend, SentimentView sentiment,
                              QualityView quality, List<PlatformView> platforms, List<PeerView> peers,
                              RiskView risk, ReadinessView readiness,
                              BaselineView baseline, List<DeltaView> deltas, List<ChangeView> changes,
                              String scopeMode, ProductRankingView productRanking) {
        public TopicBundle {
            deltas = deltas == null ? List.of() : List.copyOf(deltas);
            changes = changes == null ? List.of() : List.copyOf(changes);
        }
    }

    /** 供 controller 直接返回的解析结果（候选列表也走 ApiResponse）。 */
    public record ResolveResponse(String datasetKey, ResolutionView resolution, List<String> seriesNames) {
    }

    public record MapWrapper(Map<String, Object> values) {
    }
}
