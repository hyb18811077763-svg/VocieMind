package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveRequest;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenRequest;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.UUID;

/**
 * AI 服务远程端口：
 * - Product/Auth (/internal/v1/products/resolve, /internal/v1/auth/scope-token) -> backend:8081
 * - Analytics (/internal/v1/analytics/{query,evidence,snapshots}) -> voicemind-analytics:8082
 */
@Slf4j
@Component
public class RemoteAnalyticsPort {

    private final RestClient backendClient;
    private final RestClient analyticsClient;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final String serviceSecret;

    public RemoteAnalyticsPort(
            @Value("${voicemind.clients.backend-base-url:http://127.0.0.1:8081}") String backendUrl,
            @Value("${voicemind.clients.analytics-base-url:http://127.0.0.1:8082}") String analyticsUrl,
            @Value("${voicemind.security.service-secret:voicemind-v21-service-hmac-secret-20261206}") String serviceSecret) {
        this.backendClient = RestClient.builder().baseUrl(backendUrl).build();
        this.analyticsClient = RestClient.builder().baseUrl(analyticsUrl).build();
        this.serviceSecret = serviceSecret;
    }

    public ProductResolveResponse resolveProducts(String datasetKey, String kind, String value,
                                                  String question, boolean allProducts, String subject) {
        String traceId = traceId();
        ProductResolveRequest req = new ProductResolveRequest(
                datasetKey, kind, value, question, allProducts, subject);
        JsonNode raw = postBackend("/internal/v1/products/resolve", subject, traceId, req);
        assertBackendSuccess("/internal/v1/products/resolve", raw);
        return mapper.convertValue(raw.path("data").isMissingNode() ? raw : raw.path("data"),
                ProductResolveResponse.class);
    }

    public ScopeTokenResponse issueScopeToken(String subject, String datasetKey,
                                              List<String> skus, boolean allSkus, List<String> platforms) {
        String traceId = traceId();
        ScopeTokenRequest req = new ScopeTokenRequest(
                subject, datasetKey, skus, allSkus, platforms, "voicemind-analytics", null, 600L);
        JsonNode raw = postBackend("/internal/v1/auth/scope-token", subject, traceId, req);
        assertBackendSuccess("/internal/v1/auth/scope-token", raw);
        return mapper.convertValue(raw.path("data").isMissingNode() ? raw : raw.path("data"),
                ScopeTokenResponse.class);
    }

    private static void assertBackendSuccess(String path, JsonNode raw) {
        if (raw == null) {
            throw new IllegalStateException("Backend internal call failed path=" + path + " code=null msg=empty response");
        }
        if (raw.has("code")) {
            int code = raw.path("code").asInt(200);
            if (code != 200 && code != 0) {
                throw new IllegalStateException("Backend internal call failed path=" + path
                        + " code=" + code + " msg=" + raw.path("message").asText());
            }
        }
    }

    public AnalyticsQueryResponse query(String scopeToken, AnalyticsQueryRequest req) {
        return analyticsClient.post()
                .uri("/internal/v1/analytics/query")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "INTERACTIVE")
                .body(req)
                .retrieve()
                .body(AnalyticsQueryResponse.class);
    }

    public AnalyticsReadinessResponse readiness(String scopeToken, AnalyticsReadinessRequest req) {
        return analyticsClient.post()
                .uri("/internal/v1/analytics/readiness")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "INTERACTIVE")
                .body(req)
                .retrieve()
                .body(AnalyticsReadinessResponse.class);
    }

    public AnalyticsEvidenceResponse evidence(String scopeToken, AnalyticsEvidenceRequest req) {
        return analyticsClient.post()
                .uri("/internal/v1/analytics/evidence")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "INTERACTIVE")
                .body(req)
                .retrieve()
                .body(AnalyticsEvidenceResponse.class);
    }

    public DataSnapshotView createSnapshot(String scopeToken, DataSnapshotCreateRequest req) {
        return analyticsClient.post()
                .uri("/internal/v1/analytics/snapshots")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, scopeToken)
                .body(req)
                .retrieve()
                .body(DataSnapshotView.class);
    }

    private JsonNode postBackend(String path, String subject, String traceId, Object body) {
        long ts = System.currentTimeMillis();
        String sig = HmacServiceSigner.signService(serviceSecret, "voicemind-ai", ts,
                subject == null ? "" : subject, traceId);
        return backendClient.post()
                .uri(path)
                .header(ServiceAuthHeaders.HEADER_TRACE_ID, traceId)
                .header(ServiceAuthHeaders.HEADER_SERVICE_ID, "voicemind-ai")
                .header(ServiceAuthHeaders.HEADER_SERVICE_TIMESTAMP, String.valueOf(ts))
                .header(ServiceAuthHeaders.HEADER_SERVICE_SIGNATURE, sig)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
    }

    private static String traceId() {
        return "ai-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
