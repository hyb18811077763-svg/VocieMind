package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 评论 + 识别结果（识别结果主战场）。
 *
 * <p>对应原架构里「Mongo / ES 存已处理商品评论明细」的角色：一条评论带上
 * 标准机型、整句情感 SA、四级标签后进入平台聚合。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "fact_comment", indexes = {
        @Index(name = "idx_comment_platform_id", columnList = "platform_comment_id", unique = true),
        @Index(name = "idx_comment_sku", columnList = "sku"),
        @Index(name = "idx_comment_publish", columnList = "publish_time"),
        @Index(name = "idx_comment_sentiment", columnList = "sentiment")
})
public class Comment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 平台评论 id —— 跨天抓取去重的依据 */
    @Column(name = "platform_comment_id", nullable = false, length = 96)
    private String platformCommentId;

    /** 评论正文（数据集里存在 2000 字以上的长评，故放宽到 4000） */
    @Column(nullable = false, length = 4000)
    private String content;

    /** 评分（1~5 星） */
    private Integer score;

    /** 整句情感 SA：1 好评 / 0 中评 / -1 差评（口语约定） */
    @Column(nullable = false)
    private Integer sentiment = 0;

    /** 好评 / 中评 / 差评 */
    @Column(name = "sentiment_label", nullable = false, length = 16)
    private String sentimentLabel = "中评";

    /** 冗余标准机型，便于聚合 */
    @Column(length = 128)
    private String sku;

    @Column(name = "product_id")
    private Long productId;

    @Column(name = "brand_id")
    private Long brandId;

    @Column(name = "category_id")
    private Long categoryId;

    @Column(name = "channel_id")
    private Long channelId;

    /** 一级模块（冗余自标签树，便于模块占比聚合） */
    @Column(name = "module_name", length = 64)
    private String moduleName;

    /** 是否追评 */
    @Column(name = "is_append")
    private Boolean appended = false;

    /** 来源平台 */
    @Column(length = 32)
    private String source;

    /** 识别引擎版本 */
    @Column(length = 32)
    private String engine = "rule-v1";

    @Column(name = "publish_time")
    private LocalDateTime publishTime;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name="cleaned_at") private LocalDateTime cleanedAt;
    @Column(name="batch_no",length=96) private String batchNo;
    @Column(name="cleaning_version",length=32) private String cleaningVersion;

    /** 识别阶段暂存的标签全路径（不入库） */
    @Transient
    private List<String> tagPaths;
}
