package com.xiaomi.eagle.official.readiness;

import java.io.IOException;

/**
 * ES 侧可见性探针：读别名上该数据集的真实文档数。
 *
 * <p>契约只有一条：<b>查不到就抛异常，绝不返回 0</b>。0 是一个"我确认这里没有文档"的
 * 确定结论，而连接失败/查询失败什么都不能确认；混淆两者会让就绪检查把"ES 挂了"
 * 报成"投影全丢"，也会把真实的可见性缺口掩盖成"数量相等"。
 */
public interface OfficialReadinessSearchPort {

    long visibleCount(String datasetKey) throws IOException;

    /**
     * 范围可见数：dataset + sku + publish 窗口（左闭右开，毫秒）内用户真能搜到的条数。
     *
     * <p>单品报告必须问这一句：全数据集可见 3 条，不代表本 SKU 当天有 3 条。
     *
     * <p>默认实现退化为数据集级（只为历史替身/第三方实现继续编译）；生产实现（ES）必须覆盖。
     * 契约不变：<b>查不到就抛异常，绝不返回 0</b>。
     */
    default long visibleCount(String datasetKey, String sku, Long fromEpochMs, Long toEpochMs)
            throws IOException {
        return visibleCount(datasetKey);
    }
}
