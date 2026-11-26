package com.xiaomi.eagle.official;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** 时间解析/业务日换算：统一用 Asia/Shanghai，不依赖 JVM 默认时区。 */
public final class OfficialTimes {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private OfficialTimes() {
    }

    /**
     * 解析上游 publishTime：支持 {@code yyyy-MM-dd HH:mm:ss}、ISO {@code yyyy-MM-ddTHH:mm:ss}、
     * 纯数字 epoch 毫秒/秒。解析失败返回 null，由调用方判 INVALID（不猜时间）。
     */
    public static LocalDateTime parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        if (v.matches("\\d{10}|\\d{13}")) {
            long n = Long.parseLong(v);
            long ms = v.length() == 10 ? n * 1000L : n;
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZONE);
        }
        String normalized = v.replace(' ', 'T');
        try {
            LocalDateTime t = LocalDateTime.parse(normalized);
            return t.withNano(0);
        } catch (DateTimeParseException ignored) {
            // 再尝试 ISO 带时区（上游偶尔送 2026-11-25T10:12:00+08:00）
        }
        try {
            return LocalDateTime.ofInstant(Instant.parse(v), ZONE);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    public static String format(LocalDateTime time) {
        return time == null ? null : OUT.format(time);
    }

    public static String bizDate(LocalDateTime time) {
        return time == null ? null : time.toLocalDate().toString();
    }

    public static LocalDate bizDateOf(LocalDateTime time) {
        return time == null ? null : time.toLocalDate();
    }

    public static long epochMs(LocalDateTime time) {
        return time == null ? 0L : time.atZone(ZONE).toInstant().toEpochMilli();
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }
}
