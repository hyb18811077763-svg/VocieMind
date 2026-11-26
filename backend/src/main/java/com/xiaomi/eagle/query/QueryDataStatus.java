package com.xiaomi.eagle.query;

/**
 * 数据状态：回答「这次查询拿到的数字可不可信」。
 *
 * <p>四个状态互斥，且都<b>不能</b>降级成「0 条」：
 * <ul>
 *   <li>{@link #OK}：查询完整成功；</li>
 *   <li>{@link #DEGRADED}：有结果但分片失败/超时，数字只能当「至少这么多」；</li>
 *   <li>{@link #DATA_MISSING}：预期存在的月份索引缺失，范围不完整；</li>
 *   <li>{@link #FAILED}：查询本身失败（连不上/异常），没有任何可信数字。</li>
 * </ul>
 */
public enum QueryDataStatus {
    OK,
    DEGRADED,
    DATA_MISSING,
    FAILED;

    public boolean trustworthy() {
        return this == OK;
    }
}
