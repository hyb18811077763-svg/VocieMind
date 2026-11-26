package com.xiaomi.eagle.ai;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 当日舆情排行的严重级别与排序口径。
 *
 * <p>这几条断言对应实施文档第 5.2 节：样本不足不能标严重；差评率超过中位数 2 倍或有预警才是严重；
 * 高于全盘差评率是关注；其余一般。阈值只在后端算，前端不得另发明一套。
 */
class OpinionRankingSeverityTest {

    @Test
    void sampleShortageNeverHigh() {
        // 差评率 100% 但只有 3 条评论：不能仅凭差评率标成严重
        assertThat(OpinionRankingService.severity(false, 100d, 10d, 20d, 0)).isEqualTo("NORMAL");
    }

    @Test
    void doubleMedianIsHigh() {
        assertThat(OpinionRankingService.severity(true, 60d, 20d, 27d, 0)).isEqualTo("HIGH");
    }

    @Test
    void alertAloneIsHighEvenBelowMedian() {
        assertThat(OpinionRankingService.severity(true, 10d, 20d, 27d, 1)).isEqualTo("HIGH");
    }

    @Test
    void aboveAverageIsWatch() {
        // 高于全盘均值但未到中位数 2 倍（23 < 30）→ 关注
        assertThat(OpinionRankingService.severity(true, 23d, 15d, 20d, 0)).isEqualTo("WATCH");
    }

    @Test
    void otherwiseNormal() {
        assertThat(OpinionRankingService.severity(true, 10d, 15d, 27d, 0)).isEqualTo("NORMAL");
    }

    @Test
    void zeroMedianDoesNotMarkEverythingHigh() {
        // 全盘无差评（中位数 0）时，不能因为 0 >= 0 就把所有商品标严重
        assertThat(OpinionRankingService.severity(true, 0d, 0d, 0d, 0)).isEqualTo("NORMAL");
    }
}
