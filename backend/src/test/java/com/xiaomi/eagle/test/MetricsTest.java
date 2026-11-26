package com.xiaomi.eagle.test;

import com.xiaomi.eagle.common.Metrics;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 统计口径：18 好 / 6 中 / 6 差，以及零分母、交叉相乘边界。 */
class MetricsTest {

    @Test
    void standardSample() {
        assertEquals(50.0, Metrics.psi(18, 6));
        assertEquals(60.0, Metrics.rate(18, 30));
        assertEquals(20.0, Metrics.rate(6, 30));
    }

    @Test
    void zeroDenominatorIsNull() {
        assertNull(Metrics.psi(0, 0));
        assertNull(Metrics.psi(0, 0));
        assertNull(Metrics.rate(0, 0));
        // 全中评：好差都为 0
        assertNull(Metrics.psi(0, 0));
        assertEquals(100.0, Metrics.rate(8, 8));
        assertNull(Metrics.rate(3, 0));
    }

    @Test
    void crossMultiplyBoundary() {
        assertTrue(Metrics.rateReaches(18, 30, new BigDecimal("40")));
        assertTrue(Metrics.rateReaches(18, 30, new BigDecimal("60")));
        assertFalse(Metrics.rateReaches(18, 30, new BigDecimal("60.001")));
        assertFalse(Metrics.rateReaches(18, 31, new BigDecimal("60")));
    }
}
