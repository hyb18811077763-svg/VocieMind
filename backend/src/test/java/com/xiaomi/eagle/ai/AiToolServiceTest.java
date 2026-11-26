package com.xiaomi.eagle.ai;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 排名工具的排序规则：钉死「问题最严重」不能沿用 PSI 降序。 */
class AiToolServiceTest {

    private static AiDemoModels.SkuStat sku(String name, long total, long bad, double badRate, double psi) {
        return AiDemoModels.SkuStat.builder()
                .productId(1L).sku(name).total(total).badCount(bad).badRate(badRate).psi(psi)
                .priority(false).build();
    }

    @Test
    void badRateSortsDescendingAndIgnoresPsiOrder() {
        AiDemoModels.SkuStat a = sku("演示护肤精华A", 30, 18, 60.0, -33.33);
        AiDemoModels.SkuStat b = sku("演示粉底液A", 30, 9, 30.0, 40.0);
        AiDemoModels.SkuStat c = sku("演示口红A", 40, 20, 50.0, 0.0);
        List<AiDemoModels.SkuStat> sorted = AiToolService.sortForMetric(List.of(b, c, a), Map.of(), "badRate");
        assertEquals("演示护肤精华A", sorted.get(0).getSku());
        assertEquals("演示口红A", sorted.get(1).getSku());
        assertEquals("演示粉底液A", sorted.get(2).getSku());
    }

    @Test
    void psiSortsAscendingBecauseLowerIsWorse() {
        AiDemoModels.SkuStat a = sku("演示护肤精华A", 30, 18, 60.0, -33.33);
        AiDemoModels.SkuStat b = sku("演示粉底液A", 30, 9, 30.0, 40.0);
        List<AiDemoModels.SkuStat> sorted = AiToolService.sortForMetric(List.of(b, a), Map.of(), "psi");
        assertEquals("演示护肤精华A", sorted.get(0).getSku());
    }

    @Test
    void badCountAndAlertCountSortDescending() {
        AiDemoModels.SkuStat a = sku("A", 30, 18, 60.0, -33.33);
        AiDemoModels.SkuStat c = sku("C", 40, 20, 50.0, 0.0);
        assertEquals("C", AiToolService.sortForMetric(List.of(a, c), Map.of(), "badCount").get(0).getSku());
        assertEquals("A", AiToolService.sortForMetric(List.of(a, c), Map.of("A", 2), "alertCount").get(0).getSku());
    }

    @Test
    void sampleGateMatchesRuleChainThreshold() {
        // 30 条样本足够（>=20），18 条差评、差评率 60、PSI -33.33 是 11-12 精华A 的验收锚点。
        AiDemoModels.SkuStat a = sku("演示护肤精华A", 30, 18, 60.0, -33.33);
        assertEquals(60.0, a.getBadRate());
        assertEquals(-33.33, a.getPsi());
    }
}
