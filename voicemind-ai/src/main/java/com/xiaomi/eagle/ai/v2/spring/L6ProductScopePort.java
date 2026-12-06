package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.harness.RemoteAnalyticsPort;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.contract.api.ProductContractDtos.CandidateView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveResponse;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;

/**
 * AI 服务远程商品授权与 QueryContext 构建端口：通过 HTTP 调用 backend (/internal/v1/products/resolve)，
 * 完全解耦 dim_product / ProductRepository。
 */
@Component
public class L6ProductScopePort implements AiProductScopePort {

    private final RemoteAnalyticsPort remotePort;
    private final MetricPolicy metricPolicy;
    private final QueryProperties queryProperties;
    private final String defaultDatasetKey;

    public L6ProductScopePort(
            RemoteAnalyticsPort remotePort,
            MetricPolicy metricPolicy,
            QueryProperties queryProperties,
            @Value("${eagle.ai.v2.default-dataset-key:ds:电商:demo}") String defaultDatasetKey) {
        this.remotePort = remotePort;
        this.metricPolicy = metricPolicy;
        this.queryProperties = queryProperties;
        this.defaultDatasetKey = defaultDatasetKey;
    }

    @Override
    public String authorize(String datasetKey) {
        String target = (datasetKey == null || datasetKey.isBlank()) ? defaultDatasetKey : datasetKey.trim();
        if (!target.startsWith("ds:")) {
            throw new BusinessException(403, "非法数据集范围: " + target);
        }
        return target;
    }

    @Override
    public Resolution resolveSku(String sku) {
        if (sku == null || sku.isBlank()) {
            return Resolution.missing(List.of(), "SKU 为空");
        }
        ProductResolveResponse resp = remotePort.resolveProducts(
                defaultDatasetKey, "SKU", sku, null, false, "ai-router");
        return toResolution(resp);
    }

    @Override
    public Optional<Resolution> resolveMentioned(String question) {
        if (question == null || question.isBlank()) {
            return Optional.empty();
        }
        try {
            ProductResolveResponse resp = remotePort.resolveProducts(
                    defaultDatasetKey, "QUESTION", null, question, false, "ai-router");
            if (resp == null || "NOT_FOUND".equals(resp.status())) {
                return Optional.empty();
            }
            return Optional.of(toResolution(resp));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                              LocalDate startDate, LocalDate endDate) {
        List<String> skus = (sku == null || sku.isBlank()) ? List.of() : List.of(sku.trim());
        return openContext(requestId, datasetKey,
                new ProductTarget(ProductTarget.SKU, sku, skus), startDate, endDate, List.of());
    }

    @Override
    public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                              LocalDate startDate, LocalDate endDate, List<String> platforms) {
        String ds = authorize(datasetKey);
        List<String> skus = target == null ? List.of() : target.skus();
        LocalDate start = startDate == null ? LocalDate.now().minusDays(7) : startDate;
        LocalDate end = endDate == null ? LocalDate.now() : endDate;
        if (end.isBefore(start)) {
            end = start;
        }
        QueryTimeRange range = new QueryTimeRange(start.atStartOfDay(), end.plusDays(1).atStartOfDay());
        QueryScope scope = new QueryScope(ds, skus, platforms == null ? List.of() : platforms, range);
        SearchView view = new SearchView("eagle-mvp-reviews-official-v2", "eagle-mvp-reviews-official",
                true, List.of(YearMonth.from(start)), List.of("remote-v21"), List.of());
        return Optional.of(new QueryContext(
                requestId,
                scope,
                MetricContract.VERSION,
                metricPolicy.version(),
                QueryBudget.of(queryProperties),
                view,
                LocalDateTime.now()
        ));
    }

    private Resolution toResolution(ProductResolveResponse resp) {
        if (resp == null) {
            return Resolution.missing(List.of(), "商品解析无响应");
        }
        List<String> candidates = resp.candidates() == null ? List.of()
                : resp.candidates().stream()
                .map(CandidateView::sku)
                .toList();
        if (resp.resolved()) {
            return Resolution.found(resp.matchKind(), resp.term(), resp.skus(), resp.reason());
        }
        if (resp.ambiguous()) {
            return Resolution.ambiguous(resp.matchKind(), resp.term(), candidates, resp.reason());
        }
        return Resolution.missing(resp.matchKind(), resp.term(), candidates, resp.reason());
    }
}
