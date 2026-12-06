package com.xiaomi.eagle.report;

import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SnapshotLeaseRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SnapshotLeaseResponse;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import java.time.LocalDateTime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 远程调用 voicemind-analytics:8082，支持 BATCH 舱壁标记、DataSnapshot 冻结与 SnapshotLease 续期/释放。
 */
@Slf4j
@Component
public class AnalyticsRemoteClient {

    private final RestClient restClient;

    public AnalyticsRemoteClient(
            @Value("${voicemind.clients.analytics-base-url:http://127.0.0.1:8082}") String analyticsBaseUrl) {
        this.restClient = RestClient.builder().baseUrl(analyticsBaseUrl).build();
    }

    public AnalyticsReadinessResponse readiness(String scopeToken, AnalyticsReadinessRequest req) {
        return restClient.post()
                .uri("/internal/v1/analytics/readiness")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "BATCH")
                .body(req)
                .retrieve()
                .body(AnalyticsReadinessResponse.class);
    }

    public AnalyticsQueryResponse query(String scopeToken, AnalyticsQueryRequest req) {
        return restClient.post()
                .uri("/internal/v1/analytics/query")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "BATCH")
                .body(req)
                .retrieve()
                .body(AnalyticsQueryResponse.class);
    }

    public AnalyticsEvidenceResponse evidence(String scopeToken, AnalyticsEvidenceRequest req) {
        return restClient.post()
                .uri("/internal/v1/analytics/evidence")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "BATCH")
                .body(req)
                .retrieve()
                .body(AnalyticsEvidenceResponse.class);
    }

    public DataSnapshotView createSnapshot(String scopeToken, DataSnapshotCreateRequest req) {
        return restClient.post()
                .uri("/internal/v1/analytics/snapshots")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .body(req)
                .retrieve()
                .body(DataSnapshotView.class);
    }

    public DataSnapshotView getSnapshot(String scopeToken, String snapshotId) {
        return restClient.get()
                .uri("/internal/v1/analytics/snapshots/{snapshotId}", snapshotId)
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .retrieve()
                .body(DataSnapshotView.class);
    }

    public SnapshotLeaseResponse acquireLease(String scopeToken, String snapshotId,
                                              String reportVersionId, long ttlDays) {
        return restClient.post()
                .uri("/internal/v1/analytics/snapshots/{snapshotId}/leases", snapshotId)
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .body(new SnapshotLeaseRequest(reportVersionId, ttlDays))
                .retrieve()
                .body(SnapshotLeaseResponse.class);
    }

    public SnapshotLeaseResponse getLease(String scopeToken, String snapshotId, String reportVersionId) {
        return restClient.get()
                .uri("/internal/v1/analytics/snapshots/{snapshotId}/leases/{ver}", snapshotId, reportVersionId)
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .retrieve()
                .body(SnapshotLeaseResponse.class);
    }

    /**
     * 确认式租约登记：在报告正式发布前申请（保留期 + 安全余量），若响应超时先用原键查状态或幂等重试一次。
     */
    public SnapshotLeaseResponse acquireLeaseConfirmed(String scopeToken, String snapshotId,
                                                        String reportVersionId,
                                                        long retentionDays, long safetyMarginDays) {
        long effectiveDays = Math.max(1L, retentionDays) + Math.max(0L, safetyMarginDays);
        RuntimeException lastError = null;
        try {
            SnapshotLeaseResponse resp = acquireLease(scopeToken, snapshotId, reportVersionId, effectiveDays);
            if (isValidConfirmedLease(resp, retentionDays)) {
                return resp;
            }
            throw new SnapshotLeaseUnavailableException(snapshotId, reportVersionId,
                    "Analytics 租约返回无效状态: " + (resp == null ? "null" : resp.status()));
        } catch (SnapshotLeaseUnavailableException e) {
            throw e;
        } catch (RuntimeException ex) {
            lastError = ex;
            log.warn("Analytics 租约首轮请求异常 snapshot={} version={}，尝试按原键对账查询: {}",
                    snapshotId, reportVersionId, ex.getMessage());
        }
        try {
            SnapshotLeaseResponse existing = getLease(scopeToken, snapshotId, reportVersionId);
            if (isValidConfirmedLease(existing, retentionDays)) {
                return existing;
            }
        } catch (RuntimeException queryEx) {
            log.warn("Analytics 租约对账查询失败 snapshot={} version={}: {}",
                    snapshotId, reportVersionId, queryEx.getMessage());
        }
        try {
            SnapshotLeaseResponse retried = acquireLease(scopeToken, snapshotId, reportVersionId, effectiveDays);
            if (isValidConfirmedLease(retried, retentionDays)) {
                return retried;
            }
            throw new SnapshotLeaseUnavailableException(snapshotId, reportVersionId,
                    "Analytics 租约重试后仍无效: " + (retried == null ? "null" : retried.status()));
        } catch (SnapshotLeaseUnavailableException e) {
            throw e;
        } catch (RuntimeException retryEx) {
            throw new SnapshotLeaseUnavailableException(snapshotId, reportVersionId,
                    "Analytics 租约未确认（发布已阻塞以保护快照一致性）: "
                            + (lastError != null ? lastError.getMessage() : retryEx.getMessage()), retryEx);
        }
    }

    private static boolean isValidConfirmedLease(SnapshotLeaseResponse resp, long minRetentionDays) {
        if (resp == null || !"ACTIVE".equalsIgnoreCase(resp.status())) {
            return false;
        }
        if (resp.leaseUntil() == null || resp.leaseUntil().isBlank()) {
            return false;
        }
        try {
            LocalDateTime until = LocalDateTime.parse(resp.leaseUntil());
            return !until.isBefore(LocalDateTime.now().plusDays(Math.max(1L, minRetentionDays)));
        } catch (Exception e) {
            return false;
        }
    }

    public SnapshotLeaseResponse releaseLease(String scopeToken, String snapshotId, String reportVersionId) {
        return restClient.delete()
                .uri("/internal/v1/analytics/snapshots/{snapshotId}/leases/{ver}", snapshotId, reportVersionId)
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .retrieve()
                .body(SnapshotLeaseResponse.class);
    }
}
