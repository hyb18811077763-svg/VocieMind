package com.xiaomi.eagle.query;

import com.xiaomi.eagle.ai.v2.harness.RemoteAnalyticsPort;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * AI 服务远程 EvidenceService 适配：换取 ScopeRefToken -> 调用 Analytics (/internal/v1/analytics/evidence)。
 */
@Service
@RequiredArgsConstructor
public class EvidenceService {

    private final RemoteAnalyticsPort remoteAnalytics;

    public record EvidenceItem(long commentId, String officialKey, String resultVersion,
                               String sku, String platform, String sentimentLabel,
                               Integer sentiment, LocalDateTime publishTime, String content,
                               List<Long> hitTagIds) {
    }

    public record EvidencePage(QueryContext context, List<EvidenceItem> items, long total,
                               int page, int size, QueryDataStatus dataStatus, List<String> reasons,
                               String resultVersion) {
    }

    public EvidencePage find(QueryContext context, EvidenceCriteria criteria, String expectedResultVersion) {
        QueryScope scope = context.scope();
        LocalDate from = scope.range().fromInclusive().toLocalDate();
        LocalDate toExclusive = scope.range().toExclusive().toLocalDate();
        int page = criteria == null ? 0 : Math.max(0, criteria.page() - 1);
        int size = criteria == null ? 20 : criteria.size();
        ScopeTokenResponse token = remoteAnalytics.issueScopeToken(
                "ai-harness", scope.datasetKey(), scope.skus(), scope.skus().isEmpty(), scope.platforms());
        AnalyticsEvidenceResponse resp = remoteAnalytics.evidence(token.scopeToken(), new AnalyticsEvidenceRequest(
                context.requestId(),
                scope.datasetKey(),
                scope.skus(),
                scope.platforms(),
                from,
                toExclusive,
                criteria == null ? null : criteria.metricId(),
                criteria == null ? List.of() : criteria.tagIds(),
                criteria == null ? null : criteria.sentiment(),
                criteria == null ? null : criteria.keyword(),
                page,
                size,
                expectedResultVersion,
                "INTERACTIVE"
        ));
        List<EvidenceItem> items = resp.items() == null ? List.of()
                : resp.items().stream().map(this::toItem).toList();
        return new EvidencePage(
                context, items, resp.total(), resp.page() + 1, resp.size(),
                QueryDataStatus.valueOf(resp.dataStatus()), resp.reasons(), resp.resultVersion());
    }

    private EvidenceItem toItem(EvidenceItemView v) {
        LocalDateTime pt = null;
        if (v.publishTime() != null && !v.publishTime().isBlank()) {
            try {
                pt = LocalDateTime.parse(v.publishTime());
            } catch (Exception ignored) {
            }
        }
        return new EvidenceItem(
                v.commentId(), v.officialKey(), v.resultVersion(), v.sku(), v.platform(),
                v.sentimentLabel(), v.sentiment(), pt, v.content(), v.hitTagIds());
    }
}
