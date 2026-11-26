package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 搜索引擎文档（倒排 + 聚合的落地形态）。
 *
 * <p>对应原架构「开放接口 → RocketMQ → 消费者写 ES document」；MVP 把 ES 换成这张宽表，
 * 搜索走 LIKE + 聚合走 fact_comment，写入链路与检索职责依然分离。
 */
@Getter
@Setter
@Entity
@Table(name = "idx_comment", indexes = {
        @Index(name = "idx_ci_comment", columnList = "commentId", unique = true),
        @Index(name = "idx_ci_sku", columnList = "sku"),
        @Index(name = "idx_ci_publish", columnList = "publishTime")
})
public class CommentIndex {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private Long commentId;
    @Column(nullable = false, length = 64)
    private String platformCommentId;
    @Column(length = 4000)
    private String content;
    @Column(length = 64)
    private String sku;
    @Column(length = 128)
    private String productTitle;
    @Column(length = 64)
    private String brandName;
    @Column(length = 64)
    private String categoryName;
    @Column(length = 32)
    private String channelName;
    @Column(nullable = false)
    private Integer sentiment;
    @Column(nullable = false, length = 8)
    private String sentimentLabel;
    @Column(nullable = false)
    private LocalDateTime publishTime;
    /** 逗号分隔的标签全路径 */
    @Column(length = 512)
    private String tagNames;
    /** 检索用扁平文本：正文 + 机型 + 标签 */
    @Column(length = 6000)
    private String searchText;
}
