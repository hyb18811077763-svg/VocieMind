package com.xiaomi.eagle.metrics;

import com.xiaomi.eagle.ai.v2.harness.RemoteAnalyticsPort;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DayPointView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.MetricValueView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SkuBucketView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.TagBucketView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AI 服务远程 MetricService 适配：经 Product/Auth 换取短期 ScopeRefToken -> 调用 Analytics (/internal/v1/analytics/query)。
 */
@Service
@RequiredArgsConstructor
public class MetricService {

    private final RemoteAnalyticsPort remoteAnalytics;

    public record MetricRequest(List<String> metricIds, List<Long> tagIds, String granularity,
                                boolean includeTrend, boolean includeDistribution) {
        public MetricRequest {
            metricIds = metricIds == null ? List.of() : List.copyOf(metricIds);
            tagIds = tagIds == null ? List.of() : List.copyOf(tagIds);
        }

        public static MetricRequest core() {
            return new MetricRequest(List.of(), List.of(), "day", true, false);
        }
    }

    public MetricModels.MetricComputation compute(QueryContext context, MetricRequest request) {
        MetricRequest req = request == null ? MetricRequest.core() : request;
        QueryScope scope = context.scope();
        LocalDate from = scope.range().fromInclusive().toLocalDate();
        LocalDate toExclusive = scope.range().toExclusive().toLocalDate();
        ScopeTokenResponse token = remoteAnalytics.issueScopeToken(
                "ai-harness", scope.datasetKey(), scope.skus(), scope.skus().isEmpty(), scope.platforms());

        AnalyticsQueryResponse resp = remoteAnalytics.query(token.scopeToken(), new AnalyticsQueryRequest(
                context.requestId(),
                scope.datasetKey(),
                scope.skus(),
                scope.platforms(),
                from,
                toExclusive,
                req.granularity(),
                req.metricIds(),
                req.tagIds(),
                req.includeTrend(),
                req.includeDistribution(),
                false,
                "INTERACTIVE"
        ));
        return toComputation(context, req, resp);
    }

    public static Double ratio(Long numerator, Long denominator) {
        if (numerator == null || denominator == null || denominator == 0L) {
            return null;
        }
        double value = numerator * 100.0 / denominator;
        return Math.round(value * 100d) / 100d;
    }

    public MetricModels.MetricComputation previous(QueryContext context, MetricRequest request) {
        QueryTimeRange prevRange = context.scope().range().previousPeriod();
        QueryScope prevScope = new QueryScope(
                context.scope().datasetKey(),
                context.scope().skus(),
                context.scope().platforms(),
                prevRange
        );
        QueryContext prevCtx = new QueryContext(
                context.requestId() + "-prev",
                prevScope,
                context.metricContractVersion(),
                context.policyVersion(),
                context.budget(),
                context.searchView(),
                context.openedAt()
        );
        return compute(prevCtx, request);
    }

    private MetricModels.MetricComputation toComputation(QueryContext ctx, MetricRequest req, AnalyticsQueryResponse resp) {
        QueryDataStatus status = QueryDataStatus.valueOf(resp.dataStatus());
        MetricModels.MetricSnapshot snapshot = new MetricModels.MetricSnapshot(
                resp.total(), resp.confirmed(), resp.negative(),
                countOf(resp.metrics(), "K"), countOf(resp.metrics(), "Q"),
                Math.round(resp.tagCoverage() * resp.negative()),
                null, status, resp.reasons(), resp.resultVersion(), resp.dataVersion()
        );
        List<MetricContract.MetricId> ids = MetricContract.parseAll(req.metricIds());
        List<MetricModels.MetricValue> values = new ArrayList<>();
        for (MetricContract.MetricId id : ids) {
            MetricValueView view = resp.metrics().get(id.id());
            if (view == null) {
                values.add(MetricModels.MetricValue.unknown(id, "Analytics 未返回指标 " + id.id()));
            } else {
                MetricStatus ms = MetricStatus.valueOf(view.status());
                values.add(new MetricModels.MetricValue(id, view.value(), view.count(), ms,
                        view.numerator(), view.denominator(), view.reason()));
            }
        }
        List<MetricModels.DayPoint> trend = new ArrayList<>();
        if (resp.trendPoints() != null) {
            for (DayPointView p : resp.trendPoints()) {
                trend.add(new MetricModels.DayPoint(LocalDate.parse(p.date()), p.total(), p.confirmed(), p.negative()));
            }
        }
        List<MetricModels.TagBucket> tags = new ArrayList<>();
        if (resp.tags() != null) {
            for (TagBucketView t : resp.tags()) {
                tags.add(new MetricModels.TagBucket(t.tagId(), t.tagName(), t.tagPath(), t.total(), t.negative()));
            }
        }
        List<MetricModels.SkuBucket> skus = new ArrayList<>();
        if (resp.skus() != null) {
            for (SkuBucketView s : resp.skus()) {
                skus.add(new MetricModels.SkuBucket(s.sku(), s.total(), s.negative()));
            }
        }
        return new MetricModels.MetricComputation(ctx, snapshot, ids, values, trend, List.of(), tags, skus,
                status, resp.reasons());
    }

    private static long countOf(Map<String, MetricValueView> map, String key) {
        MetricValueView v = map == null ? null : map.get(key);
        return v == null || v.count() == null ? 0L : v.count();
    }
}
