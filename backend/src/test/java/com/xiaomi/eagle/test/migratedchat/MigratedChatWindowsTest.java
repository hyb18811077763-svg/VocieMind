package com.xiaomi.eagle.test.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatWindows;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatWindows.Window;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 时间窗：验收文档 ① 的边界。
 *
 * <p>最容易被写错的就是「最近 7 个完整自然日」：业务日期 2026-11-20 必须得到
 * 11-13~11-19，而不是 11-14~11-20（把当天算进去）或 11-20~11-26（算到未来）。
 */
class MigratedChatWindowsTest {

    private static final LocalDate ANCHOR = LocalDate.of(2026, 11, 20);

    @Test
    void lastSevenFullDaysEndsBeforeAnchor() {
        Window window = MigratedChatWindows.resolve(ANCHOR, 7, null, ANCHOR.minusDays(1), false);
        assertEquals(LocalDate.of(2026, 11, 13), window.start());
        assertEquals(LocalDate.of(2026, 11, 20), window.endExclusive());
        assertEquals(LocalDate.of(2026, 11, 19), window.endInclusive());
        assertEquals(7, window.days());
        assertTrue(window.limitations().isEmpty());
    }

    @Test
    void endIsExclusiveButMvpQueryUsesInclusive() {
        Window window = MigratedChatWindows.resolve(ANCHOR, 3, null, ANCHOR.minusDays(1), false);
        // 左闭右开：11-17、11-18、11-19 三个自然日；给 MVP 闭区间时是 11-19。
        assertEquals(LocalDate.of(2026, 11, 17), window.start());
        assertEquals(LocalDate.of(2026, 11, 20), window.endExclusive());
        assertEquals(LocalDate.of(2026, 11, 19), window.endInclusive());
    }

    @Test
    void comparisonKeepsTwoSeparateWindows() {
        Window window = MigratedChatWindows.resolve(ANCHOR, 7, null, ANCHOR.minusDays(1), true);
        assertEquals(LocalDate.of(2026, 11, 13), window.start());
        assertEquals(LocalDate.of(2026, 11, 6), window.compareStart());
        assertEquals(LocalDate.of(2026, 11, 13), window.compareEndExclusive());
        assertEquals(LocalDate.of(2026, 11, 12), window.compareEndInclusive());
        assertTrue(window.hasComparison());
    }

    @Test
    void reportsShortCoverageInsteadOfInventingDays() {
        // 数据从 11-16 才开始：只覆盖 4 天，必须记限制，窗口起点夹到数据起点。
        Window window = MigratedChatWindows.resolve(ANCHOR, 7, LocalDate.of(2026, 11, 16),
                ANCHOR.minusDays(1), false);
        assertEquals(LocalDate.of(2026, 11, 16), window.start());
        assertEquals(LocalDate.of(2026, 11, 20), window.endExclusive());
        assertTrue(window.limitations().stream().anyMatch(n -> n.contains("只覆盖 4 个完整自然日")));
    }

    @Test
    void judgesComparisonCoverageSeparately() {
        // 本期够 7 天，对比期只有 3 天：只记对比期不完整，不影响本期窗口。
        Window window = MigratedChatWindows.resolve(ANCHOR, 7, LocalDate.of(2026, 11, 10),
                ANCHOR.minusDays(1), true);
        assertEquals(LocalDate.of(2026, 11, 13), window.start());
        assertEquals(LocalDate.of(2026, 11, 10), window.compareStart());
        List<String> notes = window.limitations();
        assertTrue(notes.stream().anyMatch(n -> n.contains("对比窗口不完整")));
        assertFalse(notes.stream().anyMatch(n -> n.contains("少于请求的 7 天")));
    }

    @Test
    void alignsToDataCutoffWhenAnchorIsPastIt() {
        Window window = MigratedChatWindows.resolve(LocalDate.of(2026, 12, 1), 7, null,
                LocalDate.of(2026, 11, 20), false);
        assertEquals(LocalDate.of(2026, 11, 14), window.start());
        assertEquals(LocalDate.of(2026, 11, 21), window.endExclusive());
        assertEquals(LocalDate.of(2026, 11, 20), window.endInclusive());
        assertTrue(window.limitations().stream().anyMatch(n -> n.contains("数据截止日")));
    }
}
