package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 商品 / SKU。
 *
 * <p>title 是爬虫抓回来的原始长标题，sku 是 NLP 归一后的标准机型，
 * 两者都要留：前者用于回溯识别，后者用于聚合。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "dim_product", indexes = {
        @Index(name = "idx_product_sku", columnList = "sku"),
        @Index(name = "idx_product_category", columnList = "category_id")
})
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 原始标题（爬虫抓取的长文案） */
    @Column(length = 512)
    private String title;

    /** 标准机型（识别归一后的短名） */
    @Column(nullable = false, length = 128)
    private String sku;

    @Column(name = "brand_id")
    private Long brandId;

    @Column(name = "category_id")
    private Long categoryId;

    @Column(name = "channel_id")
    private Long channelId;

    /** 平台侧商品 id / skuId */
    @Column(name = "external_sku_id", length = 64)
    private String externalSkuId;

    @Column(precision = 12, scale = 2)
    private BigDecimal price;

    /** 商品状态：在售 / 下架 */
    @Column(length = 16)
    private String status = "在售";

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();
}
