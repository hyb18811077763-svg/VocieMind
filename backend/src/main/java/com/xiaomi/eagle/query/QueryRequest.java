package com.xiaomi.eagle.query;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 查询请求（HTTP 入口与内核共用）。
 *
 * <p>时间语义固定为 <b>左闭右开</b>：{@code from} 含、{@code to} 不含。
 * 只给日期时按上海自然日 00:00 解释（{@code from=2026-11-18,to=2026-11-25} 表示 7 个完整自然日）；
 * 需要更细的边界时用 {@code fromTime/toTime}（Asia/Shanghai 本地时间）。
 * 两者都不给 → 默认最近 7 个完整自然日，<b>不含今天</b>（今天还在写入，纳入只会让差评率抖动）。
 *
 * <p>商品定位四选一：{@code sku / spu / series / alias}，同时给多个直接报错——
 * 「又给 sku 又给系列」时选哪个都是猜。
 *
 * <p>第五种范围是 {@code scopeMode=ALL_PRODUCTS}（全部商品）：不与四选一同时出现，
 * 由服务端把当前可查询的商品全集解析成显式 sku 集合。为什么不直接「不带 sku 就不加过滤」：
 * 那样等于放弃授权范围，ES 会把数据集里所有商品都算进来（含没有权限的商品）。
 */
public record QueryRequest(String datasetKey,
                           String sku,
                           String spu,
                           String series,
                           String alias,
                           List<String> platforms,
                           LocalDate from,
                           LocalDate to,
                           LocalDateTime fromTime,
                           LocalDateTime toTime,
                           String granularity,
                           List<String> metricIds,
                           List<Long> tagIds,
                           Integer sentiment,
                           Boolean compare,
                           Integer page,
                           Integer size,
                           String requestId,
                           String scopeMode) {

    /** 全部商品模式的显式取值。 */
    public static final String ALL_PRODUCTS = "ALL_PRODUCTS";

    public QueryRequest {
        platforms = platforms == null ? List.of() : List.copyOf(platforms);
        metricIds = metricIds == null ? List.of() : List.copyOf(metricIds);
        tagIds = tagIds == null ? List.of() : List.copyOf(tagIds);
    }

    /** 是否「全部商品」范围（显式声明，不靠字段缺失推断）。 */
    public boolean allProducts() {
        return scopeMode != null && ALL_PRODUCTS.equalsIgnoreCase(scopeMode.trim());
    }

    /** 规范化的范围模式：未声明时为 SINGLE_PRODUCT。 */
    public String scopeModeName() {
        return allProducts() ? ALL_PRODUCTS : "SINGLE_PRODUCT";
    }

    /**
     * 范围模式自校验：未知模式、全局与单品条件混用都在这里拒绝。
     *
     * <p>必须独立成方法并在解析之前调用：如果只在 {@link #productQuery()} 里校验，
     * 全局模式根本不会走 productQuery，{@code scopeMode=ALL_PRODUCTS&sku=9601} 就会被静默当成全局。
     */
    public void validateScope() {
        if (scopeMode != null && !scopeMode.isBlank()
                && !ALL_PRODUCTS.equalsIgnoreCase(scopeMode.trim())
                && !"SINGLE_PRODUCT".equalsIgnoreCase(scopeMode.trim())) {
            // 不认识的范围模式必须报错：静默按单品处理会让「全部商品」变成一个商品的数字
            throw new IllegalArgumentException("不支持的 scopeMode：" + scopeMode
                    + "（只支持 " + ALL_PRODUCTS + " / SINGLE_PRODUCT）");
        }
        if (allProducts() && (hasText(sku) || hasText(spu) || hasText(series) || hasText(alias))) {
            throw new IllegalArgumentException("scopeMode=" + ALL_PRODUCTS
                    + " 与 sku / spu / series / alias 互斥，不要同时给");
        }
    }

    /** 商品定位（四选一）；全部商品模式返回 null，由调用方走全集解析。 */
    public ProductQuery productQuery() {
        validateScope();
        if (allProducts()) {
            return null;
        }
        int provided = 0;
        ProductQuery query = null;
        if (hasText(sku)) {
            provided++;
            query = new ProductQuery(ProductQuery.Kind.SKU, sku);
        }
        if (hasText(spu)) {
            provided++;
            query = new ProductQuery(ProductQuery.Kind.SPU, spu);
        }
        if (hasText(series)) {
            provided++;
            query = new ProductQuery(ProductQuery.Kind.SERIES, series);
        }
        if (hasText(alias)) {
            provided++;
            query = new ProductQuery(ProductQuery.Kind.ALIAS, alias);
        }
        if (provided > 1) {
            throw new IllegalArgumentException("sku / spu / series / alias 只能四选一，不要同时给多个");
        }
        if (query == null) {
            throw new IllegalArgumentException("必须提供 sku / spu / series / alias 之一");
        }
        return query;
    }

    /** 解析时间范围；不合法时抛 IllegalArgumentException（由统一异常处理转 400）。 */
    public QueryTimeRange resolveRange(LocalDate today, QueryProperties properties) {
        if (fromTime != null || toTime != null) {
            if (fromTime == null || toTime == null) {
                throw new IllegalArgumentException("fromTime 与 toTime 必须同时提供");
            }
            return new QueryTimeRange(fromTime, toTime);
        }
        if (from != null || to != null) {
            if (from == null || to == null) {
                throw new IllegalArgumentException("from 与 to 必须同时提供（左闭右开，to 不含）");
            }
            return new QueryTimeRange(from.atStartOfDay(), to.atStartOfDay());
        }
        return QueryTimeRange.lastFullDays(properties.getDefaultWindowDays(), today);
    }

    public String granularityOrDay() {
        return granularity == null || granularity.isBlank() ? "day" : granularity.trim().toLowerCase();
    }

    public boolean compareOn() {
        return compare != null && compare;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
