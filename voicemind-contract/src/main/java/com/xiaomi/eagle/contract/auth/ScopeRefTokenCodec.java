package com.xiaomi.eagle.contract.auth;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * HMAC-SHA256 紧凑型 ScopeRefToken 编解码器（header.payload.sig）。
 */
public final class ScopeRefTokenCodec {

    private static final String HEADER_B64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"VMSCOPE\"}".getBytes(StandardCharsets.UTF_8));
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ScopeRefTokenCodec() {
    }

    public static String encode(ScopeRefToken token, String secret) {
        if (token == null || secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("token and secret must not be blank");
        }
        try {
            byte[] json = MAPPER.writeValueAsBytes(token);
            String body = Base64.getUrlEncoder().withoutPadding().encodeToString(json);
            String signingInput = HEADER_B64 + "." + body;
            String sig = HmacServiceSigner.hmacBase64Url(secret, signingInput);
            return signingInput + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encode ScopeRefToken", e);
        }
    }

    public static ScopeRefToken verifyAndDecode(String compact, String secret, String expectedAudience) {
        if (compact == null || compact.isBlank() || secret == null || secret.isBlank()) {
            throw new ScopeAuthException(401, "SCOPE_TOKEN_MISSING", "缺少授权凭证");
        }
        String[] parts = compact.split("\\.");
        if (parts.length != 3) {
            throw new ScopeAuthException(401, "SCOPE_TOKEN_MALFORMED", "授权凭证格式非法");
        }
        String signingInput = parts[0] + "." + parts[1];
        String expectedSig = HmacServiceSigner.hmacBase64Url(secret, signingInput);
        if (!HmacServiceSigner.constantTimeEquals(expectedSig, parts[2])) {
            throw new ScopeAuthException(401, "SCOPE_TOKEN_INVALID_SIG", "授权凭证签名无效");
        }
        ScopeRefToken token;
        try {
            byte[] json = Base64.getUrlDecoder().decode(parts[1]);
            token = MAPPER.readValue(json, ScopeRefToken.class);
        } catch (Exception e) {
            throw new ScopeAuthException(401, "SCOPE_TOKEN_DECODE_ERROR", "授权凭证解析失败");
        }
        if (expectedAudience != null && !expectedAudience.isBlank()
                && !expectedAudience.equals(token.aud())) {
            throw new ScopeAuthException(403, "SCOPE_TOKEN_AUDIENCE_MISMATCH", "授权凭证受众不匹配");
        }
        return token;
    }
}
