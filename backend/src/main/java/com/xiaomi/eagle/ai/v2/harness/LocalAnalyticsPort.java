package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.analytics.DataSnapshotService;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.CandidateView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.query.ProductQuery;
import com.xiaomi.eagle.query.ProductResolution;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * 单体模式下 Analytics 的应用内适配器。
 *
 * <p>拆分期间 AI 服务通过 HTTP 调 {@code voicemind-analytics:8082}；回迁后同一进程内直接使用
 * 既有 L6 {@link QueryService}/{@link MetricService}/{@link ProductService}，数据快照落本应用库。
 * 商品、指标、证据、权限因此与看板、周报共用同一份口径，不再有远程 DTO 漂移。
 */
@Slf4j
@Component
public class LocalAnalyticsPort {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ProductService productService;
    private final QueryService queryService;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final QueryProperties queryProperties;
    private final DataSnapshotService snapshotService;

    public LocalAnalyticsPort(ProductService productService,
                              QueryService queryService,
                              MetricService metricService,
                              MetricPolicy metricPolicy,
                              QueryProperties queryProperties,
                              DataSnapshotService snapshotService) {
        this.productService = productService;
        this.queryService = queryService;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.queryProperties = queryProperties;
        this.snapshotService = snapshotService;
    }

    /** 商品三态解析：直接走维表与 ProductService，不经过 HTTP。 */
    public ProductResolveResponse resolveProducts(String datasetKey, String kind, String value,
                                                  String question, boolean allProducts, String subject) {
        String term = "QUESTION".equalsIgnoreCase(kind) ? question : value;
        ProductQuery query = "QUESTION".equalsIgnoreCase(kind)
                ? ProductQuery.auto(term)
                : "SKU".equalsIgnoreCase(kind) ? new ProductQuery(ProductQuery.Kind.SKU, term)
                : "SPU".equalsIgnoreCase(kind) ? new ProductQuery(ProductQuery.Kind.SPU, term)
                : "SERIES".equalsIgnoreCase(kind) ? new ProductQuery(ProductQuery.Kind.SERIES, term)
                : ProductQuery.auto(term);
        ProductResolution resolution = productService.resolve(query);
        List<CandidateView> candidates = resolution.candidates().stream()
                .map(c -> new CandidateView(c.sku(), c.title(), c.status(), c.matchedBy(), c.reason()))
                .toList();
        String status = resolution.resolved() ? "RESOLVED"
                : resolution.status() == ProductResolution.Status.AMBIGUOUS ? "AMBIGUOUS" : "NOT_FOUND";
        return new ProductResolveResponse(datasetKey, status,
                resolution.matchedBy() == null ? kind : resolution.matchedBy().name(),
                term, resolution.skuCodes(), candidates, resolution.reason(), null);
    }

    /**
     * 单体内部范围凭据：不再需要跨服务 HMAC 校验，但保留 token 形状供既有调用链透传与审计。
     */
    public ScopeTokenResponse issueScopeToken(String subject, String datasetKey,
                                              List<String> skus, boolean allSkus, List<String> platforms) {
        long now = System.currentTimeMillis() / 1000L;
        String token = "local-scope-" + UUID.randomUUID().toString().replace("-", "");
        return new ScopeTokenResponse(token, token, 1L, now + 600L, now + 600L);
    }

    /** 数据就绪与修订号探测：与指标内核使用同一范围、同一口径、同一索引视图。 */
    public AnalyticsReadinessResponse readiness(String scopeToken, AnalyticsReadinessRequest req) {
        LocalDate from = req.fromInclusive() == null ? LocalDate.now(ZONE).minusDays(7) : req.fromInclusive();
        LocalDate toExclusive = req.toExclusive() == null ? LocalDate.now(ZONE).plusDays(1) : req.toExclusive();
        if (!toExclusive.isAfter(from)) {
            toExclusive = from.plusDays(1);
        }
        QueryTimeRange range = new QueryTimeRange(from.atStartOfDay(), toExclusive.atStartOfDay());
        QueryScope scope = new QueryScope(req.datasetKey(), req.skus(), req.platforms(), range);
        SearchView view = queryService.resolveSearchView(range);
        QueryContext context = new QueryContext("readiness-" + UUID.randomUUID(), scope,
                MetricContract.VERSION, metricPolicy.version(), QueryBudget.of(queryProperties), view,
                LocalDateTime.now());
        MetricModels.MetricComputation computation =
                metricService.compute(context, MetricService.MetricRequest.core());
        MetricModels.MetricSnapshot snapshot = computation.snapshot();
        boolean usable = snapshot.dataStatus() == QueryDataStatus.OK;
        String dataVersion = snapshot.dataVersion() != null ? snapshot.dataVersion() : snapshot.resultVersion();
        return new AnalyticsReadinessResponse(
                usable,
                usable ? null : String.valueOf(snapshot.dataStatus()),
                computation.reasons().isEmpty() ? null : String.join("; ", computation.reasons()),
                snapshot.total() == 0,
                dataVersion,
                req.datasetKey(),
                req.scopeKey(),
                from,
                toExclusive,
                snapshot.total(),
                null);
    }

    /** 冻结不可变数据快照（本地库），供 G4 验收后的报告发布引用与重放对账。 */
    public DataSnapshotView createSnapshot(String scopeToken, DataSnapshotCreateRequest req) {
        return snapshotService.createSnapshot(req);
    }
}
