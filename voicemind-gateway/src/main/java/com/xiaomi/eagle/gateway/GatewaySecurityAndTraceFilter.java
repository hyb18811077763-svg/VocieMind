package com.xiaomi.eagle.gateway;

import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 统一入口安全与追踪过滤器：
 * 1) 拦截外网对 /internal/** 的直连；
 * 2) 剥离所有客户端伪造的内部信任头及代理转发头（X-Forwarded-*），写入可信连接转发头；
 * 3) 生成或透传 X-Trace-Id；
 * 4) 生产模式（productionMode=true）下拒绝自报 X-User，仅校验 Authorization: Bearer 签名令牌后签发内部可信身份头。
 */
@Component
public class GatewaySecurityAndTraceFilter implements GlobalFilter, Ordered {

    private static final String BEARER_PREFIX = "Bearer ";

    private final String gatewaySecret;
    private final boolean productionMode;
    private final String authTokenSecret;

    public GatewaySecurityAndTraceFilter(String gatewaySecret) {
        this(gatewaySecret, false, gatewaySecret);
    }

    @Autowired
    public GatewaySecurityAndTraceFilter(
            @Value("${voicemind.security.gateway-secret:voicemind-v21-gateway-hmac-secret-20261206}") String gatewaySecret,
            @Value("${voicemind.security.production-mode:false}") boolean productionMode,
            @Value("${voicemind.security.auth-token-secret:voicemind-v21-gateway-hmac-secret-20261206}") String authTokenSecret) {
        this.gatewaySecret = gatewaySecret;
        this.productionMode = productionMode;
        this.authTokenSecret = (authTokenSecret == null || authTokenSecret.isBlank()) ? gatewaySecret : authTokenSecret;
    }

    @Override
    public int getOrder() {
        return -200;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        if (path != null && (path.startsWith("/internal/") || path.equals("/internal"))) {
            return writeJsonError(exchange, HttpStatus.FORBIDDEN,
                    "{\"error\":\"INTERNAL_PATH_FORBIDDEN\",\"message\":\"/internal/** 禁止通过网关访问\"}");
        }

        HttpHeaders incoming = exchange.getRequest().getHeaders();
        String existingTrace = incoming.getFirst(ServiceAuthHeaders.HEADER_TRACE_ID);
        String traceId = (existingTrace != null && !existingTrace.isBlank())
                ? existingTrace.trim()
                : "vm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        String trustedUser;
        if (productionMode) {
            trustedUser = extractVerifiedBearerUser(incoming.getFirst(HttpHeaders.AUTHORIZATION));
            if (trustedUser == null && requiresAuthenticatedApi(path)) {
                return writeJsonError(exchange, HttpStatus.UNAUTHORIZED,
                        "{\"error\":\"UNAUTHORIZED\",\"message\":\"生产入口要求有效 Bearer 认证令牌\"}");
            }
        } else {
            String bearerUser = extractVerifiedBearerUser(incoming.getFirst(HttpHeaders.AUTHORIZATION));
            String rawUser = incoming.getFirst(ServiceAuthHeaders.HEADER_USER);
            trustedUser = bearerUser != null ? bearerUser
                    : ((rawUser != null && !rawUser.isBlank()) ? rawUser.trim() : null);
        }

        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        String remoteIp = remote != null && remote.getAddress() != null
                ? remote.getAddress().getHostAddress() : "127.0.0.1";
        String scheme = exchange.getRequest().getURI().getScheme() == null
                ? "http" : exchange.getRequest().getURI().getScheme();
        String host = incoming.getFirst(HttpHeaders.HOST);

        ServerHttpRequest.Builder mutated = exchange.getRequest().mutate()
                .headers(headers -> {
                    headers.remove(ServiceAuthHeaders.HEADER_GATEWAY_USER);
                    headers.remove(ServiceAuthHeaders.HEADER_GATEWAY_VERIFIED);
                    headers.remove(ServiceAuthHeaders.HEADER_SCOPE_TOKEN);
                    headers.remove(ServiceAuthHeaders.HEADER_SERVICE_ID);
                    headers.remove(ServiceAuthHeaders.HEADER_SERVICE_TIMESTAMP);
                    headers.remove(ServiceAuthHeaders.HEADER_SERVICE_SIGNATURE);
                    headers.remove(ServiceAuthHeaders.HEADER_CALLER_CLASS);
                    headers.remove("X-Forwarded-For");
                    headers.remove("X-Forwarded-Proto");
                    headers.remove("X-Forwarded-Host");
                    if (productionMode) {
                        headers.remove(ServiceAuthHeaders.HEADER_USER);
                    }
                    headers.set("X-Forwarded-For", remoteIp);
                    headers.set("X-Forwarded-Proto", scheme);
                    if (host != null && !host.isBlank()) {
                        headers.set("X-Forwarded-Host", host);
                    }
                    headers.set(ServiceAuthHeaders.HEADER_TRACE_ID, traceId);
                    if (trustedUser != null) {
                        long now = System.currentTimeMillis();
                        String signed = HmacServiceSigner.signGatewayUser(gatewaySecret, trustedUser, now, traceId);
                        headers.set(ServiceAuthHeaders.HEADER_GATEWAY_USER, trustedUser);
                        headers.set(ServiceAuthHeaders.HEADER_GATEWAY_VERIFIED, signed);
                    }
                });

        exchange.getResponse().getHeaders().set(ServiceAuthHeaders.HEADER_TRACE_ID, traceId);
        return chain.filter(exchange.mutate().request(mutated.build()).build());
    }

    /** 签发网关 HMAC Bearer 认证令牌，格式 {@code <user>:<ts>.<hmac>}。 */
    public static String issueBearerToken(String secret, String user, long nowMillis) {
        return user + ":" + HmacServiceSigner.signGatewayUser(secret, user, nowMillis, "bearer");
    }

    public static String verifyBearerToken(String secret, String token, long nowMillis) {
        if (secret == null || secret.isBlank() || token == null || token.isBlank()) {
            return null;
        }
        int colon = token.indexOf(':');
        if (colon <= 0 || colon >= token.length() - 1) {
            return null;
        }
        String user = token.substring(0, colon).trim();
        String sigPart = token.substring(colon + 1).trim();
        if (user.isEmpty() || !HmacServiceSigner.verifyGatewayUser(secret, user, sigPart, "bearer", nowMillis)) {
            return null;
        }
        return user;
    }

    private String extractVerifiedBearerUser(String authHeader) {
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = authHeader.substring(BEARER_PREFIX.length()).trim();
        return verifyBearerToken(authTokenSecret, token, System.currentTimeMillis());
    }

    private static boolean requiresAuthenticatedApi(String path) {
        if (path == null || !path.startsWith("/api/")) {
            return false;
        }
        if (path.endsWith("/health") || path.startsWith("/api/demo/")) {
            return false;
        }
        return true;
    }

    private static Mono<Void> writeJsonError(ServerWebExchange exchange, HttpStatus status, String bodyJson) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] bytes = bodyJson.getBytes(StandardCharsets.UTF_8);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
    }
}
