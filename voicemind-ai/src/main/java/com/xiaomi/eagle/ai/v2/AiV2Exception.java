package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.common.BusinessException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/** V2 的受控错误：全部带稳定 code，HTTP 层直接映射为 4xx，不靠异常文本判断。 */
public final class AiV2Exception {

    private AiV2Exception() {
    }

    /** 同 (owner, requestId) 摘要不一致 / 跨会话复用 / 草案版本不匹配。 */
    public static BusinessException conflict(String code, String message) {
        return new BusinessException(409, code + ": " + message);
    }

    public static BusinessException tooMany(String code, String message) {
        return new BusinessException(429, code + ": " + message);
    }

    public static BusinessException forbidden(String code, String message) {
        return new BusinessException(403, code + ": " + message);
    }

    public static BusinessException notFound(String code, String message) {
        return new BusinessException(404, code + ": " + message);
    }

    public static BusinessException invalid(String code, String message) {
        return new BusinessException(400, code + ": " + message);
    }

    /** 规范化摘要：问题/语言/会话/结构化范围一起算，改一个字就是另一个请求。 */
    public static String digest(AiV2Models.SubmitCommand command) {
        String normalized = normalize(command.question())
                + "|" + command.locale()
                + "|" + command.sessionId()
                + "|" + (command.sku() == null ? "" : command.sku())
                + "|" + (command.businessDate() == null ? "" : command.businessDate())
                + "|" + (command.contextJson() == null ? "" : command.contextJson());
        return sha256(normalized);
    }

    /** 空白归一（含全角空格）+ 小写：同一句话不同输入法不会各算一个请求。 */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\u3000', ' ')
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    public static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** store 插入撞唯一约束：由调用方转成「幂等返回原记录」或 409。 */
    public static class DuplicateRequestException extends RuntimeException {
        public DuplicateRequestException(String requestId) {
            super("请求已存在: " + requestId);
        }
    }
}
