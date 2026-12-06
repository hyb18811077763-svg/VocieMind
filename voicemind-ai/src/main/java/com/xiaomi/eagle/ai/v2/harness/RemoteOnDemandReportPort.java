package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest;
import com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportResponse;
import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Optional;
import java.util.UUID;

/**
 * AI 服务远程调用 ReportService (/internal/v1/reports/on-demand) 保存按需日报/专项报告，支持超时按幂等键对账恢复。
 */
@Slf4j
@Component
public class RemoteOnDemandReportPort implements OnDemandReportPort {

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final String serviceSecret;

    public RemoteOnDemandReportPort(
            @Value("${voicemind.clients.report-base-url:http://127.0.0.1:8083}") String reportBaseUrl,
            @Value("${voicemind.security.service-secret:voicemind-v21-service-hmac-secret-20261206}") String serviceSecret) {
        this.restClient = RestClient.builder().baseUrl(reportBaseUrl).build();
        this.serviceSecret = serviceSecret;
    }

    @Override
    public OnDemandReportResponse save(OnDemandReportRequest request) {
        String traceId = "ai-rpt-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long ts = System.currentTimeMillis();
        String subject = request.ownerUser() == null ? "ai-action" : request.ownerUser();
        String sig = HmacServiceSigner.signService(serviceSecret, "voicemind-ai", ts, subject, traceId);
        try {
            JsonNode raw = restClient.post()
                    .uri("/internal/v1/reports/on-demand")
                    .header(ServiceAuthHeaders.HEADER_TRACE_ID, traceId)
                    .header(ServiceAuthHeaders.HEADER_SERVICE_ID, "voicemind-ai")
                    .header(ServiceAuthHeaders.HEADER_SERVICE_TIMESTAMP, String.valueOf(ts))
                    .header(ServiceAuthHeaders.HEADER_SERVICE_SIGNATURE, sig)
                    .body(request)
                    .retrieve()
                    .body(JsonNode.class);
            return mapper.convertValue(raw != null && !raw.path("data").isMissingNode() ? raw.path("data") : raw,
                    OnDemandReportResponse.class);
        } catch (RuntimeException ex) {
            log.warn("on-demand report save request exception idempotencyKey={}, trying status reconciliation: {}",
                    request.idempotencyKey(), ex.getMessage());
            Optional<OnDemandReportResponse> reconciled = findByIdempotencyKey(request.idempotencyKey());
            if (reconciled.isPresent() && reconciled.get().versionId() != null) {
                return reconciled.get();
            }
            throw ex;
        }
    }

    @Override
    public Optional<OnDemandReportResponse> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode raw = restClient.get()
                    .uri(uriBuilder -> uriBuilder.path("/internal/v1/reports/on-demand/status")
                            .queryParam("idempotencyKey", idempotencyKey)
                            .build())
                    .retrieve()
                    .body(JsonNode.class);
            if (raw == null) {
                return Optional.empty();
            }
            JsonNode data = !raw.path("data").isMissingNode() && !raw.path("data").isNull() ? raw.path("data") : raw;
            if (data.isMissingNode() || data.isNull() || !data.has("versionId")) {
                return Optional.empty();
            }
            return Optional.of(mapper.convertValue(data, OnDemandReportResponse.class));
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }
}
