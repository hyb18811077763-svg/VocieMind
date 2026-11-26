package com.xiaomi.eagle.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 评论导入批次。
 *
 * <p>与 {@link com.xiaomi.eagle.entity.RawCapture} 的区别：RawCapture 记「每一行原料」，
 * 这里记「一次上传」——数量、状态、失败原因和重试关系，页面按它列表。
 */
@Entity
@Getter
@Setter
@Table(name = "review_import_batch", indexes = {
        @Index(name = "idx_rib_batch_no", columnList = "batch_no", unique = true),
        @Index(name = "idx_rib_created", columnList = "created_at")
})
public class ReviewImportBatch {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "batch_no", length = 96, nullable = false)
    private String batchNo;

    @Column(name = "file_name", length = 256)
    private String fileName;

    /** 原文件落盘路径：重试与「下载原文件」都靠它，不再让用户重新上传。 */
    @Column(name = "stored_path", length = 512)
    private String storedPath;

    @Column(length = 32)
    private String platform;

    /** 目标数据集：预置样例（beauty-demo）与用户导入（user）分开统计，检索时可明确选择。 */
    @Column(name = "dataset_key", length = 32)
    private String datasetKey;

    @Column(name = "dataset_version", length = 64)
    private String datasetVersion;

    @Column(length = 16)
    private String status;

    @Column(name = "total_rows")
    private Integer totalRows = 0;
    @Column(name = "success_rows")
    private Integer successRows = 0;
    @Column(name = "duplicate_rows")
    private Integer duplicateRows = 0;
    @Column(name = "failed_rows")
    private Integer failedRows = 0;

    /** 修正后重试时指向原批次；原批次保留，便于对照「改了什么」。 */
    @Column(name = "retried_from_id")
    private Long retriedFromId;

    @Column(length = 512)
    private String message;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    /** 这批数据覆盖的业务日期范围（按行内发布时间取最小/最大值）：日报据此判断「这一天有没有批次」。 */
    @Column(name = "covered_start")
    private LocalDate coveredStart;

    @Column(name = "covered_end")
    private LocalDate coveredEnd;
}
