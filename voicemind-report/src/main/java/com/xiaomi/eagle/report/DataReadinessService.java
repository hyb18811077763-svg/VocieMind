package com.xiaomi.eagle.report;

import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Report 数据就绪门禁：通过 Product/Auth 换取短期 ScopeRefToken，调用 Analytics (/internal/v1/analytics/readiness)。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataReadinessService implements ReportReadinessPort {

    private final ProductAuthRemoteClient authClient;
    private final AnalyticsRemoteClient analyticsClient;

    @Override
    public ReportModels.Readiness check(ReportModels.ReportScope scope) {
        LocalDate[] window = ReportScopes.window(scope.reportType(), scope.bizDate());
        LocalDate from = window[0];
        LocalDate to = window[1].plusDays(1);
        List<String> skus = scope.sku() != null && !scope.sku().isBlank() ? List.of(scope.sku()) : List.of();
        try {
            ScopeTokenResponse tokenResp = authClient.issueScopeToken(
                    "report-worker", scope.datasetKey(), skus, skus.isEmpty());
            AnalyticsReadinessResponse resp = analyticsClient.readiness(
                    tokenResp.scopeToken(),
                    new AnalyticsReadinessRequest(scope.datasetKey(), skus, from, to, scope.scopeKey()));
            ReportModels.Readiness.Scope rScope = ReportScopeBlocks.of(
                    scope.datasetKey(), scope.sku(), null, from, window[1], resp.dataVersion());
            ReportModels.Readiness.Credential cred = new ReportModels.Readiness.Credential(
                    scope.datasetKey(), scope.bizDate(), from, to, resp.dataVersion(), null,
                    true, resp.dataCount() == null ? 0L : resp.dataCount(),
                    resp.blocking(), resp.note(), from, window[1], Map.of());
            if (!resp.ready()) {
                return ReportModels.Readiness.waiting(cred, rScope);
            }
            return ReportModels.Readiness.ready(cred, rScope);
        } catch (Exception e) {
            log.warn("Analytics 就绪检查不可达，返回 WAITING: {}", e.getMessage());
            return ReportModels.Readiness.waiting("ANALYTICS_UNAVAILABLE",
                    "Analytics 或 Auth 暂不可用：" + e.getMessage());
        }
    }
}
