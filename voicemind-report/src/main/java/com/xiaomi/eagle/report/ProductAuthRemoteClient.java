package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveRequest;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.RecipientResolveRequest;
import com.xiaomi.eagle.contract.api.ProductContractDtos.RecipientResolveResponse;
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
 * 远程调用 backend (/internal/v1/products/resolve, /internal/v1/auth/scope-token, /internal/v1/auth/recipients)。
 * Report 微服务不直连 dim_product。
 */
@Slf4j
@Component
public class ProductAuthRemoteClient {

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final String serviceSecret;

    public ProductAuthRemoteClient(
            @Value("${voicemind.clients.backend-base-url:http://127.0.0.1:8081}") String backendBaseUrl,
            @Value("${voicemind.security.service-secret:voicemind-v21-service-hmac-secret-20261206}") String serviceSecret) {
        this.restClient = RestClient.builder().baseUrl(backendBaseUrl).build();
        this.serviceSecret = serviceSecret;
    }

    public ProductResolveResponse resolveProducts(String subject, String datasetKey, String kind, String value, String queryText) {
        String traceId = traceId();
        ProductResolveRequest req = new ProductResolveRequest(
                datasetKey, kind, value, queryText, value == null || value.isBlank(), subject);
        JsonNode raw = postInternal("/internal/v1/products/resolve", subject, traceId, req);
        return mapper.convertValue(raw.path("data").isMissingNode() ? raw : raw.path("data"),
                ProductResolveResponse.class);
    }

    public ScopeTokenResponse issueScopeToken(String subject, String datasetKey, List<String> skus, boolean allSkus) {
        return issueScopeToken(subject, datasetKey, skus, allSkus, List.of());
    }

    public ScopeTokenResponse issueScopeToken(String subject, String datasetKey, List<String> skus,
                                              boolean allSkus, List<String> platforms) {
        String traceId = traceId();
        ScopeTokenRequest req = new ScopeTokenRequest(
                subject, datasetKey, skus, allSkus, platforms == null ? List.of() : platforms,
                "voicemind-analytics", null, 900L);
        JsonNode raw = postInternal("/internal/v1/auth/scope-token", subject, traceId, req);
        return mapper.convertValue(raw.path("data").isMissingNode() ? raw : raw.path("data"),
                ScopeTokenResponse.class);
    }

    public List<String> resolveRecipients(String reportScopeRef) {
        String traceId = traceId();
        RecipientResolveRequest req = new RecipientResolveRequest(reportScopeRef);
        try {
            JsonNode raw = postInternal("/internal/v1/auth/recipients", "report-inbox", traceId, req);
            RecipientResolveResponse resp = mapper.convertValue(
                    raw.path("data").isMissingNode() ? raw : raw.path("data"),
                    RecipientResolveResponse.class);
            return resp != null && resp.recipients() != null ? resp.recipients() : List.of("default");
        } catch (Exception e) {
            log.warn("远程解析接收人失败，降级默认接收人: {}", e.getMessage());
            return List.of("default");
        }
    }

    private JsonNode postInternal(String path, String subject, String traceId, Object body) {
        long ts = System.currentTimeMillis();
        String sig = HmacServiceSigner.signService(serviceSecret, "voicemind-report", ts,
                subject == null ? "" : subject, traceId);
        return restClient.post()
                .uri(path)
                .header(ServiceAuthHeaders.HEADER_TRACE_ID, traceId)
                .header(ServiceAuthHeaders.HEADER_SERVICE_ID, "voicemind-report")
                .header(ServiceAuthHeaders.HEADER_SERVICE_TIMESTAMP, String.valueOf(ts))
                .header(ServiceAuthHeaders.HEADER_SERVICE_SIGNATURE, sig)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
    }

    private static String traceId() {
        return "rep-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
