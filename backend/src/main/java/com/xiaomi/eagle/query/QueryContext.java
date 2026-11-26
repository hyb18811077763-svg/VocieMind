package com.xiaomi.eagle.query;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 冻结后的查询上下文：口径 + 版本 + 预算 + 索引视图 + requestId。
 *
 * <p>为什么要冻结版本：报告/AI/看板引用同一个 requestId 的数字时必须能追溯「按哪版指标定义、
 * 哪版策略阈值」算出来的。事后改配置不会让历史结论偷偷变义。
 *
 * @param metricContractVersion 指标契约版本（{@code MetricContract.VERSION}）
 * @param policyVersion         比较/阈值策略版本（{@code MetricsProperties.policyVersion}）
 * @param requestId             请求标识，贯穿日志与返回体
 * @param searchView            本次实际命中的索引视图（含缺失月份）
 */
public record QueryContext(String requestId,
                           QueryScope scope,
                           String metricContractVersion,
                           String policyVersion,
                           QueryBudget budget,
                           SearchView searchView,
                           LocalDateTime openedAt) {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public QueryContext {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId 不能为空");
        }
        if (scope == null || budget == null || searchView == null) {
            throw new IllegalArgumentException("查询上下文缺少范围/预算/索引视图");
        }
    }

    public QueryScope scope() {
        return scope;
    }

    /** 同范围换一个视图（例如证据使用同一范围、同一索引视图）。 */
    public QueryContext withScope(QueryScope nextScope) {
        return new QueryContext(requestId, nextScope, metricContractVersion, policyVersion, budget, searchView,
                openedAt);
    }
}
