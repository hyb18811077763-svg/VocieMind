package com.xiaomi.eagle.query;

/**
 * 一次查询的预算（冻结在 {@link QueryContext} 里）。
 *
 * <p>预算必须在开查前定死：同一请求里多次取数（指标 / 趋势 / 证据）如果各自按当前配置读，
 * 配置在途中被热改就会出现「分子用旧页大小、分母用新页大小」的错配。
 */
public record QueryBudget(int maxRangeDays, int pageSize, int maxConcurrency, int maxRetries,
                          int deepPageThreshold, int maxEvidence, String pitKeepAlive) {

    public QueryBudget {
        if (maxRangeDays <= 0 || pageSize <= 0 || deepPageThreshold <= 0) {
            throw new IllegalArgumentException("查询预算参数非法");
        }
    }

    public static QueryBudget of(QueryProperties properties) {
        return new QueryBudget(
                properties.getMaxRangeDays(),
                properties.getMaxPageSize(),
                properties.getMaxConcurrency(),
                properties.getMaxRetries(),
                properties.getDeepPageThreshold(),
                properties.getMaxEvidence(),
                properties.getPitKeepAlive());
    }
}
