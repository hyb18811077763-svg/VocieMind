package com.xiaomi.eagle.ai;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 今日研判 Top3 排序的硬约束（实施文档 6.3 / 15.2）：
 * - 必须按差评率，而不是 PSI 从高到低（那是「口碑好」在前）；
 * - 样本不足（< 20）的商品不能排到第一名；
 * - 排序结果里第 2、3 名就是真实商品，不做占位补齐。
 */
class AiInsightRankingTest {

    private static AiDemoModels.SkuStat sku(String name, long total, long bad, double badRate, double psi) {
        return AiDemoModels.SkuStat.builder()
                .sku(name)
                .total(total)
                .goodCount(total - bad)
                .midCount(0L)
                .badCount(bad)
                .badRate(badRate)
                .psi(psi)
                .build();
    }

    @Test
    void badRateBeatsHighPsi() {
        // PSI 越高口碑越好；若误用 skuRanking 默认序，这个商品会被排到第一
        AiDemoModels.SkuStat good = sku("口碑好但差评率低", 100, 2, 2.0, 96.0);
        AiDemoModels.SkuStat risky = sku("差评率高", 30, 18, 60.0, -33.33);

        List<AiDemoModels.SkuStat> ranked = AiInsightService.sampleFirst(
                AiToolService.sortForMetric(List.of(good, risky), Map.of(), "badRate"));

        assertThat(ranked.get(0).getSku()).isEqualTo("差评率高");
        assertThat(ranked.get(0).getBadRate()).isEqualTo(60.0);
    }

    @Test
    void sampleShortSkuIsNotFirst() {
        // 差评率 100% 但只有 5 条评论：样本不足，不能当第一名
        AiDemoModels.SkuStat tiny = sku("样本不足", 5, 5, 100.0, -100.0);
        AiDemoModels.SkuStat steady = sku("演示护肤精华A", 30, 18, 60.0, -33.33);

        List<AiDemoModels.SkuStat> ranked = AiInsightService.sampleFirst(
                AiToolService.sortForMetric(List.of(tiny, steady), Map.of(), "badRate"));

        assertThat(ranked.get(0).getSku()).isEqualTo("演示护肤精华A");
        assertThat(ranked.get(1).getSku()).isEqualTo("样本不足");
    }
}
