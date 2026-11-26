package com.xiaomi.eagle.query;

import java.util.List;

/**
 * 不可变的查询范围（L6 的唯一口径来源）。
 *
 * <p>所有取数（指标、趋势、证据、专题）都必须从同一个 {@code QueryScope} 派生查询条件：
 * 数据集 / sku 集合 / 平台集合 / 发布时间区间。少带一项就会让「指标里的 100 条」
 * 和「证据里的 87 条」对不上，而这正是看板被质疑时最难解释的问题。
 *
 * <p>{@code List.copyOf} 保证外部持有者改不了内部集合——record 的浅不可变需要显式兜住。
 */
public record QueryScope(String datasetKey,
                         List<String> skus,
                         List<String> platforms,
                         QueryTimeRange range) {

    public QueryScope {
        if (datasetKey == null || datasetKey.isBlank()) {
            throw new IllegalArgumentException("datasetKey 不能为空");
        }
        skus = skus == null ? List.of() : List.copyOf(skus);
        platforms = platforms == null ? List.of() : List.copyOf(platforms);
        if (range == null) {
            throw new IllegalArgumentException("查询时间范围不能为空");
        }
    }

    /** 同一范围内追加平台过滤（证据/专题在同一 scope 上收窄，不另开口径）。 */
    public QueryScope withPlatforms(List<String> nextPlatforms) {
        return new QueryScope(datasetKey, skus, nextPlatforms, range);
    }

    public QueryScope withRange(QueryTimeRange nextRange) {
        return new QueryScope(datasetKey, skus, platforms, nextRange);
    }

    public boolean singleSku() {
        return skus.size() == 1;
    }

    public String describe() {
        return datasetKey + "|skus=" + skus + "|platforms=" + platforms
                + "|[" + range.fromInclusive() + "," + range.toExclusive() + ")";
    }
}
