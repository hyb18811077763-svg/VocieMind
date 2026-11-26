package com.xiaomi.eagle.query;

import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 只读查询门面：把「上下文 + 指标 + 策略 + 证据」组装成对外返回体。
 *
 * <p>controller 只做参数搬运，所有口径组装都在这里，保证 HTTP / 内部复用（报告、AI）
 * 拿到的是同一份结构。任何状态都原样透出（DEGRADED / DATA_MISSING / FAILED），
 * 门面不做「降级成 0」的处理。
 */
@Service
public class QueryReadService {

    private final QueryService queryService;
    private final ProductService productService;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final EvidenceService evidenceService;

    public QueryReadService(QueryService queryService, ProductService productService,
                            MetricService metricService, MetricPolicy metricPolicy,
                            EvidenceService evidenceService) {
        this.queryService = queryService;
        this.productService = productService;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.evidenceService = evidenceService;
    }

    public QueryViews.MetricsResponse metrics(QueryRequest request) {
        return metrics(request, LocalDate.now(QueryTimeRange.ZONE));
    }

    public QueryViews.MetricsResponse metrics(QueryRequest request, LocalDate today) {
        QueryService.Opened opened = queryService.openResolved(request, today);
        QueryContext context = opened.context();
        MetricService.MetricRequest metricRequest = new MetricService.MetricRequest(request.metricIds(),
                request.tagIds(), request.granularityOrDay(), true, true);
        MetricModels.MetricComputation computation = metricService.compute(context, metricRequest);

        List<QueryViews.ComparisonView> comparisons = new ArrayList<>();
        if (request.compareOn()) {
            MetricModels.MetricComputation previous = metricService.previous(context, metricRequest);
            for (MetricContract.MetricId id : computation.requested()) {
                MetricModels.MetricValue current = computation.value(id);
                MetricModels.MetricValue before = previous.value(id);
                Double coverage = computation.snapshot().sentimentCoverage();
                MetricPolicy.PolicyVerdict verdict = metricPolicy.evaluate(
                        new MetricPolicy.PolicyInput(id, current.value(), before.value(),
                                computation.snapshot().total(), coverage, current.status(), before.status(),
                                previous.snapshot().total()),
                        MetricPolicy.Direction.ANY);
                comparisons.add(QueryViews.ComparisonView.of(id, current.value(), before.value(), verdict));
            }
        }
        return new QueryViews.MetricsResponse(context.requestId(), context.scope().datasetKey(),
                scope(context), QueryViews.ResolutionView.of(opened.resolution()),
                computation.dataStatus().name(), computation.reasons(), QueryViews.IndexView.of(context.searchView()),
                new QueryViews.VersionsView(context.metricContractVersion(), context.policyVersion()),
                coverage(computation.snapshot()), sample(computation.snapshot()),
                computation.values().stream().map(QueryReadService::metricView).toList(),
                comparisons, computation.points().stream().map(QueryReadService::pointView).toList());
    }

    public QueryViews.EvidenceResponse evidence(QueryRequest request, EvidenceCriteria criteria) {
        return evidence(request, criteria, LocalDate.now(QueryTimeRange.ZONE));
    }

    public QueryViews.EvidenceResponse evidence(QueryRequest request, EvidenceCriteria criteria, LocalDate today) {
        QueryService.Opened opened = queryService.openResolved(request, today);
        QueryContext context = opened.context();
        MetricService.MetricRequest metricRequest = new MetricService.MetricRequest(
                criteria.metricId() == null ? List.of() : List.of(criteria.metricId()),
                criteria.tagIds(), "day", false, false);
        MetricModels.MetricComputation snapshot = metricService.compute(context, metricRequest);
        EvidenceService.EvidencePage page = evidenceService.find(context, criteria,
                snapshot.snapshot().resultVersion());
        return new QueryViews.EvidenceResponse(context.requestId(), context.scope().datasetKey(),
                scope(context), QueryViews.ResolutionView.of(opened.resolution()),
                page.status().name(), page.reasons(), QueryViews.IndexView.of(context.searchView()),
                new QueryViews.VersionsView(context.metricContractVersion(), context.policyVersion()),
                page.resultVersion(), page.total(), page.page(), page.size(), evidenceItems(page));
    }

    /** 证据视图转换（tags 是原始 _source 片段，转成稳定结构）。 */
    private List<QueryViews.EvidenceItemView> evidenceItems(EvidenceService.EvidencePage page) {
        List<QueryViews.EvidenceItemView> items = new ArrayList<>();
        for (EvidenceService.EvidenceItem item : page.items()) {
            List<QueryViews.EvidenceTagView> tags = new ArrayList<>();
            item.tags().forEach(tag -> tags.add(new QueryViews.EvidenceTagView(
                    tag.path("tagId").asLong(0), tag.path("name").asText(""),
                    tag.path("level").asInt(4), tag.path("polarity").asText("NONE"),
                    tag.path("path").asText(""))));
            items.add(new QueryViews.EvidenceItemView(item.commentId(), item.officialKey(),
                    item.resultVersion(), item.sku(), item.platform(), item.sentimentLabel(), item.sentiment(),
                    item.publishTime(), item.content(), tags, item.hitTagIds()));
        }
        return items;
    }

    /** 证据服务在构造参数里注入：同一次请求里证据与指标共用同一个 requestId/版本。 */

    public QueryViews.ResolveResponse resolve(String datasetKey, String kind, String value) {
        String key = productService.requireAuthorized(datasetKey);
        ProductQuery.Kind parsed = kind == null || kind.isBlank() ? ProductQuery.Kind.AUTO
                : ProductQuery.Kind.valueOf(kind.trim().toUpperCase());
        ProductResolution resolution = productService.resolve(new ProductQuery(parsed, value));
        return new QueryViews.ResolveResponse(key, QueryViews.ResolutionView.of(resolution),
                productService.seriesNames());
    }

    // ------------------------------------------------------------------ 转换

    public static QueryViews.ScopeView scope(QueryContext context) {
        return new QueryViews.ScopeView(context.scope().skus(), context.scope().platforms(),
                context.scope().range().fromInclusive(), context.scope().range().toExclusive(),
                context.scope().range().days(), "Asia/Shanghai");
    }

    public static QueryViews.CoverageView coverage(MetricModels.MetricSnapshot snapshot) {
        return new QueryViews.CoverageView(snapshot.total(), snapshot.confirmed(), snapshot.taggedTotal(),
                snapshot.sentimentCoverage(), snapshot.tagCoverage());
    }

    public static QueryViews.SampleView sample(MetricModels.MetricSnapshot snapshot) {
        String watermark = snapshot.watermarkEpochMillis() == null ? null
                : java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(snapshot.watermarkEpochMillis()), QueryTimeRange.ZONE).toString();
        return new QueryViews.SampleView(snapshot.total(), snapshot.confirmed(), snapshot.negative(),
                snapshot.completeTagNegative(), snapshot.tagHits(), null, watermark, snapshot.resultVersion());
    }

    public static QueryViews.MetricView metricView(MetricModels.MetricValue value) {
        return new QueryViews.MetricView(value.metricId().id(), value.metricId().displayName(),
                value.metricId().kind().name(), value.value(), value.count(), value.status().code(),
                value.numerator(), value.denominator(), value.reason());
    }

    /** 分桶：缺失点 total=null（status UNKNOWN），不造 0。 */
    public static QueryViews.PointView pointView(MetricModels.DayPoint point) {
        Double rate = point.total() == null ? null : MetricService.ratio(point.negative(), point.total());
        String status = point.total() == null ? MetricStatus.UNKNOWN.code() : MetricStatus.OK.code();
        return new QueryViews.PointView(point.date().toString(), point.total(), point.confirmed(),
                point.negative(), rate, status);
    }
}
