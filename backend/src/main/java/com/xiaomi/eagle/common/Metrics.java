package com.xiaomi.eagle.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 统一统计口径。
 *
 * <p>PSI=(好评-差评)/(好评+差评)×100，分母不含中评。
 * 好评率/差评率分母为好+中+差。零分母返回 null，展示层显示“—”。
 * 对外展示保留两位、HALF_UP；阈值比较使用未按展示位四舍五入的精确值（交叉相乘）。
 */
public final class Metrics {

    private Metrics() {
    }

    /** 精确 PSI，零分母为 null。 */
    public static BigDecimal psiExact(long good, long bad) {
        long denom = good + bad;
        if (denom == 0) {
            return null;
        }
        return BigDecimal.valueOf(good - bad)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(denom), 8, RoundingMode.HALF_UP);
    }

    /** 展示用 PSI（两位 HALF_UP），零分母为 null。 */
    public static Double psi(long good, long bad) {
        return scale2(psiExact(good, bad));
    }

    /** 精确比率（0～100），零分母为 null。 */
    public static BigDecimal rateExact(long part, long total) {
        if (total == 0) {
            return null;
        }
        return BigDecimal.valueOf(part)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(total), 8, RoundingMode.HALF_UP);
    }

    /** 展示用比率（两位 HALF_UP），零分母为 null。 */
    public static Double rate(long part, long total) {
        return scale2(rateExact(part, total));
    }

    /**
     * 差评率是否达到阈值：用交叉相乘比较 part/total*100 与 threshold，
     * 不使用展示舍入值。
     */
    public static boolean rateReaches(long part, long total, BigDecimal threshold) {
        if (total <= 0 || threshold == null) {
            return false;
        }
        return BigDecimal.valueOf(part)
                .multiply(BigDecimal.valueOf(100))
                .compareTo(threshold.multiply(BigDecimal.valueOf(total))) >= 0;
    }

    public static Double scale2(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    public static Double scale2(Double value) {
        if (value == null) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
