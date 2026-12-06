package com.xiaomi.eagle.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.ProductContractDtos.RecipientResolveRequest;
import com.xiaomi.eagle.contract.api.ProductContractDtos.RecipientResolveResponse;
import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.UUID;

/**
 * 远程调用 Backend {@code /internal/v1/auth/recipients} 解析报告归属范围对应的站内信合法接收人。
 */
@Component
public class NotificationRecipientClient {

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final String serviceSecret;

    public NotificationRecipientClient(
            @Value("${voicemind.clients.backend-base-url:http://127.0.0.1:8081}") String backendBaseUrl,
            @Value("${voicemind.security.service-secret:voicemind-v21-service-hmac-secret-20261206}") String serviceSecret) {
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(2000);
        requests.setReadTimeout(5000);
        this.restClient = RestClient.builder().baseUrl(backendBaseUrl).requestFactory(requests).build();
        this.serviceSecret = serviceSecret;
    }

    public List<String> resolveRecipients(String reportScopeRef) {
        String traceId = "ntf-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long ts = System.currentTimeMillis();
        String sig = HmacServiceSigner.signService(serviceSecret, "voicemind-notification", ts,
                "notification-inbox", traceId);
        JsonNode raw = restClient.post()
                .uri("/internal/v1/auth/recipients")
                .header(ServiceAuthHeaders.HEADER_TRACE_ID, traceId)
                .header(ServiceAuthHeaders.HEADER_SERVICE_ID, "voicemind-notification")
                .header(ServiceAuthHeaders.HEADER_SERVICE_TIMESTAMP, String.valueOf(ts))
                .header(ServiceAuthHeaders.HEADER_SERVICE_SIGNATURE, sig)
                .body(new RecipientResolveRequest(reportScopeRef))
                .retrieve()
                .body(JsonNode.class);
        if (raw == null || (raw.has("code") && raw.path("code").asInt(-1) != 0)) {
            throw new IllegalStateException("授权服务未返回有效接收人响应");
        }
        RecipientResolveResponse response = mapper.convertValue(raw.has("data") ? raw.path("data") : raw,
                RecipientResolveResponse.class);
        if (response == null || response.recipients() == null
                || !java.util.Objects.equals(reportScopeRef, response.reportScopeRef())) {
            throw new IllegalStateException("授权服务返回的范围或接收人名单无效");
        }
        return response.recipients();
    }
}
