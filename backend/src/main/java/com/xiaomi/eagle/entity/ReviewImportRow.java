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

import java.time.LocalDateTime;

/**
 * 导入批次的逐行结果。
 *
 * <p>成功行也留一条记录：验收要求「从搜索点开同一条原评论」，行记录里的
 * {@code commentId} 就是那条评论的主键，不用再去猜。
 */
@Entity
@Getter
@Setter
@Table(name = "review_import_row", indexes = {
        @Index(name = "idx_rir_batch", columnList = "batch_id,row_no")
})
public class ReviewImportRow {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "batch_id", nullable = false)
    private Long batchId;

    @Column(name = "row_no", nullable = false)
    private Integer rowNo;

    @Column(name = "platform_comment_id", length = 128)
    private String platformCommentId;

    @Column(length = 128)
    private String sku;

    // 评论文本预览：TEXT 足够（64KB）。不要用 @Lob —— Hibernate 6 + MySQL 会映射成 tinytext(255B)，
    // 中文一行就撑爆；也不要放大成 LONGTEXT，预览列只存前若干字符。列类型见 db/20261126-schema-align.sql。
    @Column(name = "content_preview", columnDefinition = "TEXT")
    private String contentPreview;

    @Column(name = "publish_time")
    private LocalDateTime publishTime;

    /** SUCCESS / DUPLICATE / FAILED */
    @Column(length = 16)
    private String status;

    @Column(length = 256)
    private String reason;

    @Column(name = "comment_id")
    private Long commentId;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();
}
