package com.xiaomi.eagle.query;

import java.util.List;

/**
 * 商品维表端口（dim_product + cfg_source_id_map）。
 *
 * <p>为什么单独抽端口：真实库只有 {@code dim_product(sku,title,status,...)}，
 * 而 SPU / 系列在既有 schema 里没有列，只能来自「已确认别名」。把这些来源封在端口后面，
 * 以后接入主数据服务的 spu 表时只换实现，查询内核不动。
 */
public interface ProductCatalogPort {

    /** 全量商品行（dim_product 是维表，行数量级很小）。 */
    List<Row> products();

    /** 已确认别名行（cfg_source_id_map）。 */
    List<AliasRow> aliases();

    record Row(Long id, String sku, String title, String status, String externalSkuId,
               Long brandId, Long categoryId) {
    }

    record AliasRow(String entityType, String sourceId, Long localId) {
    }
}
