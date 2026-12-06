package com.xiaomi.eagle.metrics;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 指标值状态（四态 + 正常）。
 *
 * <p>为什么必须区分 ZERO / N/A / UNKNOWN / FAILED：
 * <ul>
 *   <li>{@link #ZERO}：口径完整、结果确实是 0（例如「当天没有差评」）；</li>
 *   <li>{@link #N_A}：分母为零，比率在数学上不存在（不能写成 0%）；</li>
 *   <li>{@link #UNKNOWN}：数据缺失/未覆盖，算不出来（不能写成 0）；</li>
 *   <li>{@link #FAILED}：查询失败，一个数字都没有（不能写成 0）。</li>
 * </ul>
 * 把这四种混成 0 会让看板显示「差评率 0%」，而这恰恰是最危险的误读。
 */
public enum MetricStatus {
    OK("OK"),
    ZERO("ZERO"),
    N_A("N/A"),
    UNKNOWN("UNKNOWN"),
    FAILED("FAILED");

    private final String code;

    MetricStatus(String code) {
        this.code = code;
    }

    @JsonValue
    public String code() {
        return code;
    }

    public boolean usable() {
        return this == OK || this == ZERO;
    }
}
