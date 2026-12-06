package com.xiaomi.eagle.contract.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public final class ReportContractDtos {

    private ReportContractDtos() {
    }

    public record OnDemandReportRequest(
            String idempotencyKey,
            String sessionId,
            String requestId,
            String ownerUser,
            String reportType,
            LocalDate bizDate,
            String scopeKey,
            String datasetKey,
            String sku,
            String dataSnapshotId,
            String dataSnapshotDigest,
            String headline,
            String factsSentence,
            String conclusion,
            Map<String, Object> metrics,
            List<Map<String, Object>> trend,
            List<String> coreIssues,
            List<Map<String, Object>> evidence,
            List<String> suggestions,
            List<String> verificationChecks,
            String analysisSnapshotId,
            String dataVersion,
            String resultVersion,
            String metricContractVersion,
            LocalDate fromDate,
            LocalDate toDate,
            List<String> platforms,
            Boolean requireAnalyticsSnapshot
    ) {
        public OnDemandReportRequest {
            platforms = platforms == null ? List.of() : List.copyOf(platforms);
        }

        public OnDemandReportRequest(
                String idempotencyKey,
                String sessionId,
                String requestId,
                String ownerUser,
                String reportType,
                LocalDate bizDate,
                String scopeKey,
                String datasetKey,
                String sku,
                String dataSnapshotId,
                String dataSnapshotDigest,
                String headline,
                String factsSentence,
                String conclusion,
                Map<String, Object> metrics,
                List<Map<String, Object>> trend,
                List<String> coreIssues,
                List<Map<String, Object>> evidence,
                List<String> suggestions,
                List<String> verificationChecks) {
            this(idempotencyKey, sessionId, requestId, ownerUser, reportType, bizDate, scopeKey,
                    datasetKey, sku, dataSnapshotId, dataSnapshotDigest, headline, factsSentence,
                    conclusion, metrics, trend, coreIssues, evidence, suggestions, verificationChecks,
                    null, null, null, null, null, null, List.of(), Boolean.TRUE);
        }
    }

    public record OnDemandReportResponse(
            Long recordId,
            Long versionId,
            Integer versionNo,
            String reportType,
            LocalDate bizDate,
            String scopeKey,
            String mode,
            String contentDigest,
            boolean created
    ) {
    }

    public record InboxMessageView(
            Long id,
            String eventId,
            Long reportId,
            Long reportVersionId,
            String reportType,
            String mode,
            String reportScopeRef,
            String title,
            String summary,
            boolean read,
            String createdAt,
            String readAt
    ) {
    }
}
