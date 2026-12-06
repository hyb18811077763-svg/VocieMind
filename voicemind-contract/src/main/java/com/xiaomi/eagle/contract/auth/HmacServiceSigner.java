package com.xiaomi.eagle.contract.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * 内部服务调用与网关注入头的 HMAC-SHA256 签名与校验工具。
 */
public final class HmacServiceSigner {

    private static final String ALG = "HmacSHA256";
    private static final long DEFAULT_MAX_SKEW_MS = 120_000L;

    private HmacServiceSigner() {
    }

    public static String signService(String secret, String serviceId, long timestampMillis,
                                     String subject, String traceId) {
        String payload = nullSafe(serviceId) + "|" + timestampMillis + "|"
                + nullSafe(subject) + "|" + nullSafe(traceId);
        return hmacBase64Url(secret, payload);
    }

    public static boolean verifyService(String secret, String serviceId, long timestampMillis,
                                        String subject, String traceId, String signature, long nowMillis) {
        if (secret == null || secret.isBlank() || serviceId == null || serviceId.isBlank()
                || signature == null || signature.isBlank()) {
            return false;
        }
        if (Math.abs(nowMillis - timestampMillis) > DEFAULT_MAX_SKEW_MS) {
            return false;
        }
        String expected = signService(secret, serviceId, timestampMillis, subject, traceId);
        return constantTimeEquals(expected, signature);
    }

    public static String signGatewayUser(String secret, String user, long timestampMillis, String traceId) {
        String payload = "gw|" + nullSafe(user) + "|" + timestampMillis + "|" + nullSafe(traceId);
        return timestampMillis + "." + hmacBase64Url(secret, payload);
    }

    public static boolean verifyGatewayUser(String secret, String user, String gatewayVerifiedHeader,
                                            String traceId, long nowMillis) {
        if (secret == null || secret.isBlank() || user == null || user.isBlank()
                || gatewayVerifiedHeader == null || gatewayVerifiedHeader.isBlank()) {
            return false;
        }
        int dot = gatewayVerifiedHeader.indexOf('.');
        if (dot <= 0) {
            return false;
        }
        long ts;
        try {
            ts = Long.parseLong(gatewayVerifiedHeader.substring(0, dot));
        } catch (NumberFormatException e) {
            return false;
        }
        if (Math.abs(nowMillis - ts) > DEFAULT_MAX_SKEW_MS) {
            return false;
        }
        String expected = signGatewayUser(secret, user, ts, traceId);
        return constantTimeEquals(expected, gatewayVerifiedHeader);
    }

    public static String hmacBase64Url(String secret, String message) {
        try {
            Mac mac = Mac.getInstance(ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALG));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC signing failed", e);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }
}
