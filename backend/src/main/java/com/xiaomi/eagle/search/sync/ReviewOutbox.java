package com.xiaomi.eagle.search.sync;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 评论索引 Outbox：与评论写入同一事务落库，异步消费到 ES。
 *
 * <p>为什么不是「写完评论再发 MQ」：事务回滚或进程崩溃时两种存储会分叉。Outbox 与业务数据同生共死，
 * 消费端按 {@code commentId} 幂等写入，重放不会重复计数。
 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "review_index_outbox", indexes = {
        @Index(name = "idx_outbox_status", columnList = "status,id"),
        @Index(name = "idx_outbox_comment", columnList = "comment_id"),
        @Index(name = "idx_outbox_biz", columnList = "dataset_key,biz_date,status")
})
public class ReviewOutbox {

    public static final String UPSERT = "UPSERT";
    public static final String DELETE = "DELETE";

    public static final String PENDING = "PENDING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "comment_id", nullable = false)
    private Long commentId;

    @Column(name = "dataset_key", length = 64)
    private String datasetKey;

    /** 评论所属上海业务日：完成凭据按「数据集 + 业务日」判断当天是否还有未落 ES 的变更。 */
    @Column(name = "biz_date")
    private LocalDate bizDate;

    @Column(nullable = false, length = 16)
    private String action = UPSERT;

    /** 写入 ES 用的版本号：只有更大的版本能覆盖，迟到消息会被拒。 */
    @Column(name = "doc_version", nullable = false)
    private Long docVersion;

    @Column(nullable = false, length = 16)
    private String status = PENDING;

    @Column(nullable = false)
    private Integer attempts = 0;

    @Column(name = "last_error", length = 400)
    private String lastError;

    @Column(name = "next_attempt_at")
    private LocalDateTime nextAttemptAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();
}
