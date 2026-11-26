package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.ViewModels;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 只测纯规则：优先 SKU 选择、标签分散判断。不启动 Spring 上下文。 */
class AiDemoServiceTest {

    private final AiDemoService service =
            new AiDemoService(null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, new com.xiaomi.eagle.ai.AiProperties());

    private static AiDemoModels.SkuStat sku(String name, long total, long bad, double badRate) {
        return AiDemoModels.SkuStat.builder()
                .sku(name).total(total).badCount(bad).badRate(badRate).priority(false).build();
    }

    private static AiDemoModels.AlertBrief alert(String target) {
        return AiDemoModels.AlertBrief.builder().targetName(target).status("RESOLVED").build();
    }

    private static ViewModels.FocusPoint tag(String name, long negative) {
        return ViewModels.FocusPoint.builder().tagName(name).negativeCount(negative).total(negative).build();
    }

    @Test
    void picksSkuWithAlertWhenSampleIsEnough() {
        AiDemoModels.SkuStat a = sku("A", 30, 18, 60);
        AiDemoModels.SkuStat b = sku("B", 30, 9, 30);
        AiDemoModels.SkuStat picked = service.pickPriority(List.of(a, b), List.of(alert("A")));
        assertEquals("A", picked.getSku());
        assertTrue(picked.getPriority());
    }

    @Test
    void ignoresSmallSampleWhenChoosingPriority() {
        AiDemoModels.SkuStat tiny = sku("A", 10, 8, 80);
        AiDemoModels.SkuStat normal = sku("B", 30, 18, 60);
        AiDemoModels.SkuStat picked = service.pickPriority(List.of(tiny, normal), List.of());
        assertEquals("B", picked.getSku());
    }

    @Test
    void dispersionWhenManyThinNegativeTags() {
        List<ViewModels.FocusPoint> spread = List.of(
                tag("t1", 2), tag("t2", 2), tag("t3", 2), tag("t4", 2), tag("t5", 2));
        assertTrue(service.isDispersion(spread, 18));
    }

    @Test
    void notDispersedWhenOneTagDominates() {
        List<ViewModels.FocusPoint> focus = List.of(
                tag("包装", 33), tag("t2", 1), tag("t3", 1), tag("t4", 1));
        assertFalse(service.isDispersion(focus, 18));
    }
}
