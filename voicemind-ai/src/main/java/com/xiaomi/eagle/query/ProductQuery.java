package com.xiaomi.eagle.query;

/** 商品解析输入：{@code kind=auto} 时按 sku → 别名 → 系列/SPU 的顺序尝试。 */
public record ProductQuery(Kind kind, String value) {

    public enum Kind {
        AUTO, SKU, SPU, SERIES, ALIAS
    }

    public ProductQuery {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("sku/spu/系列不能为空");
        }
        value = value.trim();
        kind = kind == null ? Kind.AUTO : kind;
    }

    public static ProductQuery auto(String value) {
        return new ProductQuery(Kind.AUTO, value);
    }
}
