package com.xiaomi.eagle.contract.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public final class AnalyticsContractDtos {

    private AnalyticsContractDtos() {
    }

    public enum CallerClass {
        INTERACTIVE, BATCH
    }

    public record AnalyticsQueryRequest(
            String requestId,
            String datasetKey,
            List<String> skus,
            List<String> platforms,
            LocalDate fromInclusive,
            LocalDate toExclusive,
            String granularity,
            List<String> metricIds,
            List<Long> tagIds,
            boolean includeTrend,
            boolean includeTags,
            boolean includePrevious,
            String callerClass
    ) {
    }

    public record MetricValueView(
            String metricId,
            String displayName,
            String kind,
            Double value,
            Long count,
            String status,
            Long numerator,
            Long denominator,
            String reason
    ) {
    }

    public record DayPointView(
            String date,
            Long total,
            Long confirmed,
            Long negative,
            Double rate,
            String status
    ) {
    }

    public record TagBucketView(
            Long tagId,
            String tagName,
            String tagPath,
            long total,
            long negative
    ) {
    }

    public record SkuBucketView(
            String sku,
            long total,
            long confirmed,
            long negative
    ) {
    }

    public record PolicyVerdictView(
            String verdict,
            Double delta,
            List<String> reasons,
            String policyVersion
    ) {
    }

    public record AnalyticsQueryResponse(
            String requestId,
            String datasetKey,
            String dataStatus,
            List<String> reasons,
            String metricContractVersion,
            String policyVersion,
            String resultVersion,
            String dataVersion,
            long total,
            long confirmed,
            long negative,
            long positive,
            long neutral,
            long unconfirmed,
            double sentimentCoverage,
            double tagCoverage,
            Map<String, MetricValueView> metrics,
            Map<String, MetricValueView> previousMetrics,
            PolicyVerdictView riseVerdict,
            List<DayPointView> trendPoints,
            List<TagBucketView> tags,
            List<SkuBucketView> skus,
            List<String> targetIndices,
            List<String> missingIndices
    ) {
    }

    public record AnalyticsEvidenceRequest(
            String requestId,
            String datasetKey,
            List<String> skus,
            List<String> platforms,
            LocalDate fromInclusive,
            LocalDate toExclusive,
            String metricId,
            List<Long> tagIds,
            Integer sentiment,
            String keyword,
            int page,
            int size,
            String resultVersion,
            String callerClass
    ) {
    }

    public record EvidenceItemView(
            long commentId,
            String officialKey,
            String resultVersion,
            String sku,
            String platform,
            String sentimentLabel,
            Integer sentiment,
            String publishTime,
            String content,
            List<Long> hitTagIds
    ) {
    }

    public record AnalyticsEvidenceResponse(
            String requestId,
            String dataStatus,
            List<String> reasons,
            String resultVersion,
            long total,
            int page,
            int size,
            List<EvidenceItemView> items
    ) {
    }

    public record AnalyticsReadinessRequest(
            String datasetKey,
            List<String> skus,
            LocalDate fromInclusive,
            LocalDate toExclusive,
            String scopeKey,
            List<String> platforms
    ) {
        public AnalyticsReadinessRequest {
            skus = skus == null ? List.of() : List.copyOf(skus);
            platforms = platforms == null ? List.of() : List.copyOf(platforms);
        }

        public AnalyticsReadinessRequest(
                String datasetKey,
                List<String> skus,
                LocalDate fromInclusive,
                LocalDate toExclusive,
                String scopeKey) {
            this(datasetKey, skus, fromInclusive, toExclusive, scopeKey, List.of());
        }
    }

    public record AnalyticsReadinessResponse(
            boolean ready,
            String blocking,
            String note,
            boolean zeroComments,
            String dataVersion,
            String datasetKey,
            String scopeKey,
            LocalDate windowStart,
            LocalDate windowEndExclusive,
            Long dataCount,
            Integer coveredWindows
    ) {
    }

    public record DataSnapshotCreateRequest(
            String requestId,
            String datasetKey,
            List<String> skus,
            List<String> platforms,
            LocalDate fromInclusive,
            LocalDate toExclusive,
            String metricContractVersion,
            String policyVersion,
            String dataVersion,
            String resultVersion,
            String visibilityPolicy,
            Map<String, Object> metrics,
            List<Map<String, Object>> trendPoints,
            List<Map<String, Object>> tags,
            List<EvidenceItemView> evidence,
            Integer ttlHours
    ) {
    }

    public record DataSnapshotView(
            String snapshotId,
            String datasetKey,
            List<String> skus,
            List<String> platforms,
            LocalDate fromInclusive,
            LocalDate toExclusive,
            String metricContractVersion,
            String policyVersion,
            String dataVersion,
            String resultVersion,
            String contentDigest,
            String scopeHash,
            Map<String, Object> metrics,
            List<Map<String, Object>> trendPoints,
            List<Map<String, Object>> tags,
            List<EvidenceItemView> evidence,
            String createdAt,
            String expiresAt
    ) {
    }

    public record SnapshotLeaseRequest(
            String reportVersionId,
            Long ttlDays
    ) {
    }

    public record SnapshotLeaseResponse(
            String snapshotId,
            String reportVersionId,
            String status,
            String leaseUntil
    ) {
    }
}
