package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.entity.Product;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日期 / 商品 / 品类解析：规则链路与工具接口共用，必须钉死。 */
class AiQueryParserTest {

    /** explicitRange 只认「明确日期」；相对说法返回 null，好让调用方决定跟谁走。 */
    @Test
    void explicitRangeIgnoresRelativeWords() {
        LocalDate day = LocalDate.of(2026, 11, 4);
        assertNull(AiQueryParser.explicitRange("这个范围最近的差评主要在哪", day));
        assertNull(AiQueryParser.explicitRange("本周整体怎么样", day));
        LocalDate[] iso = AiQueryParser.explicitRange("2026-11-04 差评呢", day);
        assertEquals(LocalDate.of(2026, 11, 4), iso[0]);
        LocalDate[] shortDate = AiQueryParser.explicitRange("11-02 整体怎么样", day);
        assertEquals(LocalDate.of(2026, 11, 2), shortDate[0]);
    }

    private static final LocalDate DAY = LocalDate.of(2026, 11, 12);
    private static final LocalDate MIN = LocalDate.of(2026, 10, 15);
    private static final LocalDate MAX = LocalDate.of(2026, 11, 13);

    private static Product product(String title) {
        Product p = new Product();
        p.setId(1L);
        p.setTitle(title);
        p.setSku(title);
        p.setExternalSkuId("beauty-demo-0-a");
        return p;
    }

    @Test
    void todayIsRequestDayNotCalendarToday() {
        LocalDate[] range = AiQueryParser.resolveRange("今天什么商品问题比较严重", DAY);
        assertEquals(DAY, range[0]);
        assertEquals(DAY, range[1]);
    }

    @Test
    void yesterdayAndWeekAreRelativeToRequestDay() {
        LocalDate[] yesterday = AiQueryParser.resolveRange("昨天的差评", DAY);
        assertEquals(LocalDate.of(2026, 11, 11), yesterday[0]);

        LocalDate[] week = AiQueryParser.resolveRange("最近差评是不是在上升", DAY);
        assertEquals(LocalDate.of(2026, 11, 6), week[0]);
        assertEquals(DAY, week[1]);

        LocalDate[] shortDate = AiQueryParser.resolveRange("11-11 的口红评论", DAY);
        assertEquals(LocalDate.of(2026, 11, 11), shortDate[0]);
    }

    @Test
    void outOfDatasetRangeIsRejected() {
        assertThrows(com.xiaomi.eagle.common.BusinessException.class,
                () -> AiQueryParser.requireInRange(LocalDate.of(2025, 1, 1), MIN, MAX));
    }

    @Test
    void toolRangeFallsBackToDayAndRejectsReversedWindow() {
        LocalDate[] none = AiQueryParser.toolRange(java.util.Map.of(), DAY, MIN, MAX);
        assertEquals(DAY, none[0]);
        assertEquals(DAY, none[1]);

        LocalDate[] single = AiQueryParser.toolRange(java.util.Map.of("date", "今天"), DAY, MIN, MAX);
        assertEquals(DAY, single[0]);

        assertThrows(com.xiaomi.eagle.common.BusinessException.class, () -> AiQueryParser.toolRange(
                java.util.Map.of("startDate", "2026-11-12", "endDate", "2026-11-11"), DAY, MIN, MAX));
        assertThrows(com.xiaomi.eagle.common.BusinessException.class, () -> AiQueryParser.toolRange(
                java.util.Map.of("date", "2025-01-01"), DAY, MIN, MAX));
    }

    @Test
    void aliasesCoverShortNameAndExternalSkuId() {
        Product p = product("演示护肤精华A");
        assertTrue(AiQueryParser.aliases(p).contains("精华A"));
        assertTrue(AiQueryParser.aliases(p).contains("beauty-demo-0-a"));

        Product matched = AiQueryParser.matchProduct("精华A今天怎么样", List.of(p));
        assertEquals("演示护肤精华A", matched.getTitle());

        Product byExternal = AiQueryParser.matchProduct("beauty-demo-0-a 表现如何", List.of(p));
        assertEquals(1L, byExternal.getId());
    }

    @Test
    void missingProductIsRejectedWithItsName() {
        com.xiaomi.eagle.common.BusinessException e = assertThrows(
                com.xiaomi.eagle.common.BusinessException.class,
                () -> AiQueryParser.requireProduct("精华Z", List.of(product("演示护肤精华A"))));
        assertTrue(e.getMessage().contains("未找到商品"));
    }

    @Test
    void categoryWordsMapToOfficialNamesAndUnknownCategoryIsRejected() {
        assertEquals("护肤精华", AiQueryParser.categoryOf("精华类怎么样"));
        assertEquals("口红", AiQueryParser.requireCategory("口红"));
        assertThrows(com.xiaomi.eagle.common.BusinessException.class,
                () -> AiQueryParser.requireCategory("洗发水"));
    }
}
