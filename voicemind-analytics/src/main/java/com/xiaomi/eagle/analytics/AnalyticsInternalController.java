package com.xiaomi.eagle.analytics;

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
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Analytics 内部授权分析、只读快照与租约接口。
 */
@RestController
public class AnalyticsInternalController {

    private final AnalyticsScopeVerifier scopeVerifier;
    private final AnalyticsBulkhead bulkhead;
    private final AuthorizedEsQueryEngine queryEngine;
    private final DataSnapshotService snapshotService;

    public AnalyticsInternalController(AnalyticsScopeVerifier scopeVerifier,
                                       AnalyticsBulkhead bulkhead,
                                       AuthorizedEsQueryEngine queryEngine,
                                       DataSnapshotService snapshotService) {
        this.scopeVerifier = scopeVerifier;
        this.bulkhead = bulkhead;
        this.queryEngine = queryEngine;
        this.snapshotService = snapshotService;
    }

    @GetMapping("/api/analytics/health")
    public Map<String, Object> health() {
        return Map.of("service", "voicemind-analytics", "status", "UP");
    }

    @PostMapping("/internal/v1/analytics/query")
    public AnalyticsQueryResponse query(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @RequestHeader(value = ServiceAuthHeaders.HEADER_CALLER_CLASS, required = false) String callerClassHeader,
            @RequestBody AnalyticsQueryRequest req) {
        ScopeRefRecord record = scopeVerifier.verify(scopeToken, req.datasetKey(), req.skus());
        String effectiveClass = callerClassHeader != null ? callerClassHeader : req.callerClass();
        return bulkhead.execute(effectiveClass, () -> queryEngine.query(req, record));
    }

    @PostMapping("/internal/v1/analytics/evidence")
    public AnalyticsEvidenceResponse evidence(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @RequestHeader(value = ServiceAuthHeaders.HEADER_CALLER_CLASS, required = false) String callerClassHeader,
            @RequestBody AnalyticsEvidenceRequest req) {
        ScopeRefRecord record = scopeVerifier.verify(scopeToken, req.datasetKey(), req.skus());
        String effectiveClass = callerClassHeader != null ? callerClassHeader : req.callerClass();
        return bulkhead.execute(effectiveClass, () -> queryEngine.evidence(req, record));
    }

    @PostMapping("/internal/v1/analytics/readiness")
    public AnalyticsReadinessResponse readiness(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @RequestHeader(value = ServiceAuthHeaders.HEADER_CALLER_CLASS, required = false) String callerClassHeader,
            @RequestBody AnalyticsReadinessRequest req) {
        ScopeRefRecord record = scopeVerifier.verify(scopeToken, req.datasetKey(), req.skus());
        return bulkhead.execute(callerClassHeader != null ? callerClassHeader : "BATCH",
                () -> queryEngine.readiness(req, record));
    }

    @PostMapping("/internal/v1/analytics/snapshots")
    public DataSnapshotView createSnapshot(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @RequestBody DataSnapshotCreateRequest req) {
        scopeVerifier.verify(scopeToken, req.datasetKey(), req.skus());
        return snapshotService.createSnapshot(req);
    }

    @GetMapping("/internal/v1/analytics/snapshots/{snapshotId}")
    public DataSnapshotView getSnapshot(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @PathVariable String snapshotId) {
        ScopeRefRecord record = scopeVerifier.verify(scopeToken, null, null);
        return snapshotService.getAuthorizedSnapshot(snapshotId, record);
    }

    @PostMapping("/internal/v1/analytics/snapshots/{snapshotId}/leases")
    public SnapshotLeaseResponse acquireLease(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @PathVariable String snapshotId,
            @RequestBody SnapshotLeaseRequest req) {
        scopeVerifier.verify(scopeToken, null, null);
        return snapshotService.acquireLease(snapshotId, req);
    }

    @GetMapping("/internal/v1/analytics/snapshots/{snapshotId}/leases/{reportVersionId}")
    public SnapshotLeaseResponse getLease(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @PathVariable String snapshotId,
            @PathVariable String reportVersionId) {
        scopeVerifier.verify(scopeToken, null, null);
        return snapshotService.getLease(snapshotId, reportVersionId);
    }

    @DeleteMapping("/internal/v1/analytics/snapshots/{snapshotId}/leases/{reportVersionId}")
    public SnapshotLeaseResponse releaseLease(
            @RequestHeader(value = ServiceAuthHeaders.HEADER_SCOPE_TOKEN, required = false) String scopeToken,
            @PathVariable String snapshotId,
            @PathVariable String reportVersionId) {
        scopeVerifier.verify(scopeToken, null, null);
        return snapshotService.releaseLease(snapshotId, reportVersionId);
    }
}
