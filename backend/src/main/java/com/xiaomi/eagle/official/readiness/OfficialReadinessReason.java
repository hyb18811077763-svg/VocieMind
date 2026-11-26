package com.xiaomi.eagle.official.readiness;

/**
 * 一条结构化原因：稳定编码 + 中文说明 + 受影响数量。
 *
 * <p>{@code count} 用 {@code -1} 表示"数量未知"（Mongo/MySQL/ES 任一不可达都属这一类），
 * 不用 0——0 是一个可以被误读成"没有问题"的确定结论。
 */
public record OfficialReadinessReason(String code, String message, long count) {

    public static OfficialReadinessReason unknown(String code, String message) {
        return new OfficialReadinessReason(code, message, -1L);
    }
}
