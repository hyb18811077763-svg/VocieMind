package com.xiaomi.eagle.collect.micrawler;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 员工侧结果待发送记录。
 *
 * <p>抓完先把结果写进这张表，再尝试发 MQ。发送失败不影响任务确认：
 * 结果已在库里，补发是时间问题，不是数据丢失问题。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_result_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_collect_result_outbox_event", columnNames = "event_id"),
        indexes = @Index(name = "idx_collect_result_outbox_state", columnList = "status,next_attempt_at"))
public class CollectResultOutbox {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "batch_id", nullable = false)
    private Long batchId;

    @Column(nullable = false, length = 128)
    private String topic;

    /** 版本化 JSON 消息体；显式 LONGTEXT，避免 ddl-auto 把列收窄成 TINYTEXT。 */
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String message;

    /** PENDING / SENDING / SENT / FAILED */
    @Column(nullable = false, length = 16)
    private String status = "PENDING";

    @Column(nullable = false)
    private Integer attempts = 0;

    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt = LocalDateTime.now();

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    /**
     * 结果本身的判定（SUCCESS / FAILED）。
     *
     * <p>与发送状态分开记：一条 FAILED 的结果消息也可能「已送达」，
     * 老板侧靠它区分「采集失败」和「结果送不出去」。
     */
    @Column(name = "result_status", length = 16)
    private String resultStatus;

    /** 无法送达时的分类：RESULT_DELIVERY_FAILED / BROKER_UNAVAILABLE …，供老板侧对账取用。 */
    @Column(name = "failure_class", length = 48)
    private String failureClass;

    /** 结果正文的持久化副本不在这里（在 message 里），这里只记重放次数。 */
    @Column(name = "replay_count", nullable = false)
    private Integer replayCount = 0;

    /** 确认送达时间；为空表示还没送达。 */
    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;
}
