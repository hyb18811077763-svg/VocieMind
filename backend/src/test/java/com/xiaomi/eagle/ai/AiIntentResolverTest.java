package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.Product;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 意图识别只做规则：五类可枚举，识别不了就报错，不把原句丢给模型。
 * 断言只覆盖「识别成什么 + 取数范围」，不碰数据库。
 */
class AiIntentResolverTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 12);
    private static final LocalDate MIN = LocalDate.of(2026, 10, 15);
    private static final LocalDate MAX = LocalDate.of(2026, 11, 13);

    private static List<Product> products() {
        return List.of(
                product(1L, "演示护肤精华A", "beauty-demo-0-a"),
                product(2L, "演示粉底液A", "beauty-demo-1-a"),
                product(3L, "演示口红A", "beauty-demo-2-a"));
    }

    private static Product product(Long id, String title, String sku) {
        Product product = new Product();
        product.setId(id);
        product.setTitle(title);
        product.setSku(sku);
        return product;
    }

    private static AiIntentResolver.Resolution resolve(String text) {
        return AiIntentResolver.resolve(text, DAY, MIN, MAX, products());
    }

    @Test
    void recognisesSkuQuestionByChineseAlias() {
        AiIntentResolver.Resolution resolution = resolve("精华A今天怎么样");
        assertEquals(AiIntentResolver.Intent.SKU_STATUS, resolution.intent());
        assertEquals("演示护肤精华A", resolution.skuName());
        assertEquals(1L, resolution.productId());
        assertEquals(DAY, resolution.start());
        assertEquals(DAY, resolution.end());
    }

    @Test
    void recognisesSkuQuestionByInternalId() {
        AiIntentResolver.Resolution resolution = resolve("beauty-demo-1-a 表现如何");
        assertEquals(AiIntentResolver.Intent.SKU_STATUS, resolution.intent());
        assertEquals("演示粉底液A", resolution.skuName());
    }

    @Test
    void recognisesOverview() {
        assertEquals(AiIntentResolver.Intent.OVERVIEW, resolve("今天整体怎么样").intent());
    }

    @Test
    void recognisesTrendWithWeekWindow() {
        AiIntentResolver.Resolution resolution = resolve("最近差评是不是在上升");
        assertEquals(AiIntentResolver.Intent.TREND, resolution.intent());
        assertEquals(DAY.minusDays(6), resolution.start());
        assertEquals(DAY, resolution.end());
    }

    @Test
    void recognisesNegativeReasonWithCategory() {
        AiIntentResolver.Resolution resolution = resolve("口红差评在抱怨什么");
        assertEquals(AiIntentResolver.Intent.NEGATIVE_REASON, resolution.intent());
        assertNull(resolution.skuName());
        assertEquals("口红", resolution.category());
    }

    @Test
    void recognisesAlertFollowWithExplicitDate() {
        AiIntentResolver.Resolution resolution = resolve("11-12 预警该怎么跟");
        assertEquals(AiIntentResolver.Intent.ALERT_FOLLOW, resolution.intent());
        assertEquals(LocalDate.of(2026, 11, 12), resolution.start());
        assertNull(resolution.category());
    }

    @Test
    void rejectsSmallTalkWithoutCallingModel() {
        BusinessException error = assertThrows(BusinessException.class, () -> resolve("随便聊聊天"));
        assertEquals(true, error.getMessage().contains("目前只支持查看总览"));
    }

    @Test
    void rejectsDateOutsideDataset() {
        BusinessException error = assertThrows(BusinessException.class, () -> resolve("2025-01-01 整体怎么样"));
        assertEquals(true, error.getMessage().contains("超出数据集区间"));
    }

    /**
     * 页面已经冻结成单日时，「最近」不能再自己按锚点往前数 7 天。
     *
     * <p>这是真实踩到的坑：编辑器选 2026-11-04 → 冻结窗口 11-04~11-04 →
     * 旧引擎把「最近」解释成 10-29~11-04 → 数据集从 11-01 起 → 直接报「超出数据集区间」，
     * 用户看到的是一次莫名其妙的失败。窗口必须先用冻结值，再校验。
     */
    @Test
    void pinnedSingleDayWinsOverRelativeWeekWord() {
        LocalDate day = LocalDate.of(2026, 11, 4);
        AiIntentResolver.Resolution resolution = AiIntentResolver.resolve("这个范围最近的差评主要在哪",
                day, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 26), products(),
                new LocalDate[]{day, day});
        // 句子里有「最近」→ 意图判成 TREND（旧规则如此，这里不动意图映射，只钉范围）
        assertEquals(AiIntentResolver.Intent.TREND, resolution.intent());
        assertEquals(day, resolution.start());
        assertEquals(day, resolution.end());
    }

    /** 问句里点名了某天，仍以问句为准：页面范围不能把用户明确写的日期改掉。 */
    @Test
    void explicitDateInQuestionStillWinsOverPinned() {
        LocalDate pinnedDay = LocalDate.of(2026, 11, 4);
        AiIntentResolver.Resolution resolution = AiIntentResolver.resolve("11-02 整体怎么样",
                pinnedDay, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 26), products(),
                new LocalDate[]{pinnedDay, pinnedDay});
        assertEquals(LocalDate.of(2026, 11, 2), resolution.start());
    }

    /** 没有冻结窗口时保持旧语义：「最近」仍是锚点前 7 天（这里锚点=末日，故意越界以证明没被悄悄改掉）。 */
    @Test
    void relativeWindowStillExpandsWithoutPinned() {
        LocalDate day = LocalDate.of(2026, 11, 4);
        BusinessException error = assertThrows(BusinessException.class,
                () -> AiIntentResolver.resolve("最近差评主要在哪", day,
                        LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 26), products()));
        assertEquals(true, error.getMessage().contains("超出数据集区间"));
    }

    @Test
    void mapsPresetQuestionsToIntents() {
        assertEquals(AiIntentResolver.Intent.SKU_STATUS, AiIntentResolver.forQuestion("Q1"));
        assertEquals(AiIntentResolver.Intent.NEGATIVE_REASON, AiIntentResolver.forQuestion("Q2"));
        assertEquals(AiIntentResolver.Intent.ALERT_FOLLOW, AiIntentResolver.forQuestion("Q3"));
        assertEquals(AiIntentResolver.Intent.NEGATIVE_REASON, AiIntentResolver.forQuestion("Q4"));
        assertNull(AiIntentResolver.forQuestion("Q9"));
    }
}
