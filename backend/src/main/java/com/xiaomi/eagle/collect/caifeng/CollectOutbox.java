package com.xiaomi.eagle.collect.caifeng;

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
 * 派发 Outbox（老板侧）。
 *
 * <p>任务消息先落库、再发送：发送成功标记 SENT，失败保留记录并按退避补发。
 * 这样「事务提交了但 MQ 挂了」不会丢任务，重启后仍能补发。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_collect_outbox_event", columnNames = "event_id"),
        indexes = @Index(name = "idx_collect_outbox_state", columnList = "status,next_attempt_at"))
public class CollectOutbox {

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

    /**
     * 版本化 JSON 消息体。
     *
     * <p>这里不用 {@code @Lob}：Hibernate 6 在 MySQL 上会把它映射成 TINYTEXT（上限 255 字节），
     * 而 ddl-auto=update 会照着实体改列类型，把已经建好的 LONGTEXT 收窄，消息一长就插入失败。
     * 显式声明列类型，脚本与实体同源。
     */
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
}
