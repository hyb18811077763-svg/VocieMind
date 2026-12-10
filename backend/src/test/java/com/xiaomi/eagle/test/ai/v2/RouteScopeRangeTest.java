package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiV2Models;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 显式页面范围优先于问句里的相对时间：问「最近7天」但页面锁定 11-07~11-13 时，
 * 必须按用户锁定的范围取数，不能悄悄换成系统今天往前 7 天。
 */
class RouteScopeRangeTest {

    @Test
    void metricQuestionWithoutProductAsksForProduct() {
        AiV2Harness h = new AiV2Harness();
        try {
            AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                    "最近7天差评率是多少", "OVERVIEW", null, null, "ds:美妆:demo",
                    LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13), false,
                    java.util.List.of(), true);
            AiV2Models.RouteGateResult gate = h.routeGate.pin(intent, "r-missing");
            assertTrue(!gate.ok() && gate.clarification());
            assertEquals("SKU_MISSING", gate.rejection().code());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void explicitPageRangeWinsOverRelativeQuestion() {
        AiV2Harness h = new AiV2Harness();
        try {
            LocalDate from = LocalDate.of(2026, 11, 7);
            LocalDate to = LocalDate.of(2026, 11, 13);
            AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                    "演示护肤精华A 最近7天差评率是多少", "OVERVIEW", "SKU-1", null, "ds:美妆:demo",
                    from, to, false, java.util.List.of(), true);
            AiV2Models.RouteGateResult gate = h.routeGate.pin(intent, "r-range");
            assertTrue(gate.ok());
            assertEquals(from, gate.route().startDate());
            assertEquals(to, gate.route().endDate());
        } finally {
            h.shutdown();
        }
    }
}
