package com.xiaomi.eagle.notification;

import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 独立 Notification 服务身份鉴权守卫：
 * <ul>
 *   <li>生产/网关模式下严格校验 {@code X-Authenticated-User + X-Gateway-Verified} HMAC 签名，拒绝伪造身份与直连访问；</li>
 *   <li>本地/测试模式下仅放行白名单 {@code X-User} 或有效管理员口令 {@code X-Admin-Token}，默认 fail-closed。</li>
 * </ul>
 */
@Slf4j
@Service
public class NotificationAccessGuard {

    public static final String HEADER_ADMIN_TOKEN = "X-Admin-Token";
    private static final List<String> PROXY_HEADERS = List.of(
            "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host");

    private final boolean requireAuth;
    private final boolean trustGatewayHeader;
    private final boolean requireGatewayProxy;
    private final String gatewaySecret;
    private final String allowedUsers;
    private final String adminToken;

    public NotificationAccessGuard(
            @Value("${voicemind.notification.require-auth:true}") boolean requireAuth,
            @Value("${voicemind.notification.trust-gateway-header:false}") boolean trustGatewayHeader,
            @Value("${voicemind.notification.require-gateway-proxy:false}") boolean requireGatewayProxy,
            @Value("${voicemind.security.gateway-secret:}") String gatewaySecret,
            @Value("${voicemind.notification.allowed-users:}") String allowedUsers,
            @Value("${voicemind.notification.admin-token:}") String adminToken) {
        this.requireAuth = requireAuth;
        this.trustGatewayHeader = trustGatewayHeader;
        this.requireGatewayProxy = requireGatewayProxy;
        this.gatewaySecret = gatewaySecret == null ? "" : gatewaySecret.trim();
        this.allowedUsers = allowedUsers == null ? "" : allowedUsers.trim();
        this.adminToken = adminToken == null ? "" : adminToken.trim();
    }

    public String requireUser(HttpHeaders headers, String action) {
        // ① 开启网关代理强校验时拦截绕过网关的直连请求。
        if (requireGatewayProxy && !isProxied(headers)) {
            throw new NotificationAccessException(403, "拒绝直连访问：站内信接口必须经由网关访问");
        }
        String gatewayUser = decode(header(headers, ServiceAuthHeaders.HEADER_GATEWAY_USER));
        String selfUser = decode(header(headers, ServiceAuthHeaders.HEADER_USER));
        String adminHdr = header(headers, HEADER_ADMIN_TOKEN);

        if (!requireAuth) {
            String any = !gatewayUser.isBlank() ? gatewayUser : selfUser;
            return any.isBlank() ? "anonymous" : any;
        }
        if (isValidAdminToken(adminHdr)) {
            String who = !gatewayUser.isBlank() ? gatewayUser : selfUser;
            return who.isBlank() ? "admin" : who;
        }

        // ② 可信网关模式下校验 HMAC 签名；非网关模式下校验用户白名单。
        if (trustGatewayHeader) {
            if (gatewayUser.isBlank()) {
                throw new NotificationAccessException(401, action + "需要经过网关认证");
            }
            String sig = header(headers, ServiceAuthHeaders.HEADER_GATEWAY_VERIFIED);
            String traceId = header(headers, ServiceAuthHeaders.HEADER_TRACE_ID);
            if (!gatewaySecret.isBlank()
                    && !HmacServiceSigner.verifyGatewayUser(
                    gatewaySecret, gatewayUser, sig, traceId, System.currentTimeMillis())) {
                log.warn("notification access denied invalid gateway HMAC user={} action={}", gatewayUser, action);
                throw new NotificationAccessException(403, "网关签名校验失败，拒绝" + action);
            }
            return gatewayUser;
        }

        String candidate = !gatewayUser.isBlank() ? gatewayUser : selfUser;
        if (candidate.isBlank()) {
            throw new NotificationAccessException(401, action + "需要登录身份");
        }
        if (!allowlist().contains(candidate.toLowerCase(Locale.ROOT))) {
            throw new NotificationAccessException(403, "越权访问：用户 " + candidate + " 无权" + action);
        }
        return candidate;
    }

    private Set<String> allowlist() {
        Set<String> set = new LinkedHashSet<>();
        if (allowedUsers.isBlank()) {
            return set;
        }
        Arrays.stream(allowedUsers.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .forEach(set::add);
        return set;
    }

    private boolean isValidAdminToken(String raw) {
        if (raw == null || raw.isBlank() || adminToken.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(raw.trim().getBytes(StandardCharsets.UTF_8),
                adminToken.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isProxied(HttpHeaders headers) {
        if (headers == null) {
            return false;
        }
        for (String h : PROXY_HEADERS) {
            String v = headers.getFirst(h);
            if (v != null && !v.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static String header(HttpHeaders headers, String name) {
        return headers == null ? null : headers.getFirst(name);
    }

    private static String decode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return URLDecoder.decode(raw.trim(), StandardCharsets.UTF_8).trim();
        } catch (IllegalArgumentException e) {
            return raw.trim();
        }
    }
}
