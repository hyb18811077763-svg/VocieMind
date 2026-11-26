package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 采集任务（采风工程提交 → 爬虫平台执行 → 回传落库）。 */
@Getter
@Setter
@Entity
@Table(name = "ops_crawl_task")
public class CrawlTask {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_no", nullable = false, length = 64)
    private String taskNo;

    /** 任务类型：PRODUCT / COMMENT */
    @Column(name = "task_type", nullable = false, length = 32)
    private String taskType;

    /** 目标平台：京东 / 天猫 / 小米商城 */
    @Column(nullable = false, length = 32)
    private String platform;

    /** 目标 URL 或接口地址 */
    @Column(name = "target_url", length = 512)
    private String targetUrl;

    /** 目标商品 id / skuId */
    @Column(name = "target_key", length = 64)
    private String targetKey;

    @Column(name = "product_title", length = 512)
    private String productTitle;

    /** 状态：PENDING / RUNNING / SUCCESS / FAILED */
    @Column(nullable = false, length = 16)
    private String status = "PENDING";

    @Column(name = "total_count")
    private Integer totalCount = 0;

    @Column(name = "success_count")
    private Integer successCount = 0;

    @Column(name = "fail_count")
    private Integer failCount = 0;

    @Column(length = 512)
    private String message;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
}
