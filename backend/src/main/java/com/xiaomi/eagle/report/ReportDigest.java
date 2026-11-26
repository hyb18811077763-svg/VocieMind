package com.xiaomi.eagle.report;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 摘要工具：正文/快照/PDF 统一用 SHA-256 十六进制。
 *
 * <p>摘要同时承担三件事：断点恢复时的内容核验、PDF 对象键里的版本标识、
 * 以及「同一版本重复写入不同内容」的冲突判定。所以只保留一个实现，
 * 避免各处自己拼摘要导致对不上。
 */
public final class ReportDigest {

    private ReportDigest() {
    }

    public static String sha256(String text) {
        return sha256(text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes == null ? new byte[0] : bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }
}
