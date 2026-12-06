package com.xiaomi.eagle.gateway;

import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "voicemind.security.gateway-secret=test-gateway-secret-20261206"
)
class GatewaySecurityAndRoutingTest {

    private static HttpServer aiServer;
    private static HttpServer reportServer;
    private static HttpServer notificationServer;
    private static HttpServer analyticsServer;
    private static HttpServer backendServer;
    private static final Map<String, Map<String, String>> LAST_HEADERS = new ConcurrentHashMap<>();

    @DynamicPropertySource
    static void registerUpstreams(DynamicPropertyRegistry registry) throws IOException {
        aiServer = startUpstream("ai");
        reportServer = startUpstream("report");
        notificationServer = startUpstream("notification");
        analyticsServer = startUpstream("analytics");
        backendServer = startUpstream("backend");

        registry.add("VOICEMIND_AI_URI", () -> "http://127.0.0.1:" + aiServer.getAddress().getPort());
        registry.add("VOICEMIND_REPORT_URI", () -> "http://127.0.0.1:" + reportServer.getAddress().getPort());
        registry.add("VOICEMIND_NOTIFICATION_URI", () -> "http://127.0.0.1:" + notificationServer.getAddress().getPort());
        registry.add("VOICEMIND_ANALYTICS_URI", () -> "http://127.0.0.1:" + analyticsServer.getAddress().getPort());
        registry.add("VOICEMIND_BACKEND_URI", () -> "http://127.0.0.1:" + backendServer.getAddress().getPort());
    }

    private static HttpServer startUpstream(String name) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Map<String, String> captured = new ConcurrentHashMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> {
                if (!v.isEmpty()) {
                    captured.put(k.toLowerCase(), v.get(0));
                }
            });
            LAST_HEADERS.put(name, captured);
            byte[] resp = ("{\"upstream\":\"" + name + "\",\"path\":\"" + exchange.getRequestURI().getPath() + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        return server;
    }

    @AfterAll
    static void tearDown() {
        if (aiServer != null) aiServer.stop(0);
        if (reportServer != null) reportServer.stop(0);
        if (notificationServer != null) notificationServer.stop(0);
        if (analyticsServer != null) analyticsServer.stop(0);
        if (backendServer != null) backendServer.stop(0);
    }

    @Autowired
    private WebTestClient webTestClient;

    @Test
    void stripsSpoofedHeadersSignsTrustedUserAndRoutesEachService() {
        LAST_HEADERS.clear();

        // 1) AI route + spoofed headers stripped + valid X-Gateway-Verified signed
        webTestClient.get().uri("/api/ai/health")
                .header(ServiceAuthHeaders.HEADER_USER, "alice")
                .header(ServiceAuthHeaders.HEADER_GATEWAY_USER, "spoofed-admin")
                .header(ServiceAuthHeaders.HEADER_GATEWAY_VERIFIED, "spoofed-sig")
                .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, "spoofed-scope")
                .header(ServiceAuthHeaders.HEADER_SERVICE_ID, "spoofed-svc")
                .header(ServiceAuthHeaders.HEADER_CALLER_CLASS, "INTERACTIVE")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists(ServiceAuthHeaders.HEADER_TRACE_ID)
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("ai");

        Map<String, String> aiHeaders = LAST_HEADERS.get("ai");
        assertThat(aiHeaders.get("x-authenticated-user")).isEqualTo("alice");
        assertThat(aiHeaders).doesNotContainKeys("x-scope-token", "x-service-id", "x-caller-class");
        String traceId = aiHeaders.get("x-trace-id");
        String verified = aiHeaders.get("x-gateway-verified");
        assertThat(HmacServiceSigner.verifyGatewayUser(
                "test-gateway-secret-20261206", "alice", verified, traceId, System.currentTimeMillis()))
                .isTrue();

        // 2) Report route -> report upstream; Notifications route -> independent notification upstream
        webTestClient.get().uri("/api/reports/list")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("report");

        webTestClient.get().uri("/api/notifications/inbox")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("notification");

        webTestClient.get().uri("/api/ai/report-records")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("report");

        // 3) Analytics route -> analytics upstream
        webTestClient.get().uri("/api/analytics/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("analytics");

        // 4) Legacy AI & Fallback -> backend upstream
        webTestClient.get().uri("/api/ai/sessions")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("backend");

        webTestClient.get().uri("/api/products")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.upstream").isEqualTo("backend");

        // 5) /internal/** blocked at gateway
        webTestClient.get().uri("/internal/v1/analytics/query")
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.error").isEqualTo("INTERNAL_PATH_FORBIDDEN");
    }

    @Test
    void productionModeRejectsBareXUserStripsForwardedHeadersAndAcceptsSignedBearer() {
        LAST_HEADERS.clear();
        String secret = "prod-secret-20261206";
        GatewaySecurityAndTraceFilter prodFilter = new GatewaySecurityAndTraceFilter(secret, true, secret);
        WebTestClient prodClient = WebTestClient.bindToWebHandler(exchange -> {
                    Map<String, String> captured = new ConcurrentHashMap<>();
                    exchange.getRequest().getHeaders().forEach((k, v) -> {
                        if (!v.isEmpty()) captured.put(k.toLowerCase(), v.get(0));
                    });
                    LAST_HEADERS.put("prod", captured);
                    exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.OK);
                    return exchange.getResponse().setComplete();
                })
                .webFilter((exchange, chain) -> prodFilter.filter(exchange, chain::filter))
                .build();

        // 1) 仅带自报 X-User 在生产模式下被 401 拒绝
        prodClient.get().uri("/api/reports/records")
                .header(ServiceAuthHeaders.HEADER_USER, "alice")
                .header("X-Forwarded-For", "1.2.3.4")
                .exchange()
                .expectStatus().isUnauthorized();

        // 2) 带签名 Bearer 令牌放行，清理伪造 X-Forwarded-* 与 X-User，并重签 X-Authenticated-User + X-Gateway-Verified
        String bearer = GatewaySecurityAndTraceFilter.issueBearerToken(secret, "bob", System.currentTimeMillis());
        prodClient.get().uri("/api/reports/records")
                .header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                .header(ServiceAuthHeaders.HEADER_USER, "spoofed-alice")
                .header("X-Forwarded-For", "9.9.9.9")
                .header("X-Forwarded-Proto", "spoofed-proto")
                .exchange()
                .expectStatus().isOk();

        Map<String, String> captured = LAST_HEADERS.get("prod");
        assertThat(captured.get("x-authenticated-user")).isEqualTo("bob");
        assertThat(captured).doesNotContainKey("x-user");
        assertThat(captured.get("x-forwarded-for")).isNotEqualTo("9.9.9.9");
        assertThat(HmacServiceSigner.verifyGatewayUser(
                secret, "bob", captured.get("x-gateway-verified"), captured.get("x-trace-id"),
                System.currentTimeMillis())).isTrue();
    }
}
