package com.xiaomi.eagle.common;

/** 全局常量。 */
public final class Constants {

    private Constants() {
    }

    // ---------------------------------------------------------------- 情感

    /** 口语约定：好评约 1、中评 0、差评 -1。 */
    public static final int SA_SCORE_GOOD = 1;
    public static final int SA_SCORE_MID = 0;
    public static final int SA_SCORE_BAD = -1;

    /** 情感标签文案。 */
    public static final String SA_GOOD = "好评";
    public static final String SA_MID = "中评";
    public static final String SA_BAD = "差评";

    public static final String LABEL_GOOD = "好评";
    public static final String LABEL_NEUTRAL = "中评";
    public static final String LABEL_BAD = "差评";

    // ---------------------------------------------------------------- 标签

    public static final int TAG_LEVEL_1 = 1;
    public static final int TAG_LEVEL_2 = 2;
    public static final int TAG_LEVEL_3 = 3;
    public static final int TAG_LEVEL_4 = 4;

    /** 四级标签极性。 */
    public static final String POLARITY_POSITIVE = "POSITIVE";
    public static final String POLARITY_NEGATIVE = "NEGATIVE";
    public static final String POLARITY_NONE = "NONE";

    // ---------------------------------------------------------------- 渠道

    public static final String CHANNEL_JD = "京东";
    public static final String CHANNEL_TMALL = "天猫";
    public static final String CHANNEL_XIAOMI = "小米商城";
}
