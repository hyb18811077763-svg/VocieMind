package com.xiaomi.eagle.report;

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
 * 通知记录：发布成功、最终失败、数据超时各一条。
 *
 * <p>用业务事件标识去重（例如 {@code REPORT_PUBLISHED:<versionId>}），
 * 发送状态与日报发布状态分开记录，通知发不出去不影响报告可用。
 */
@Getter
@Setter
@Entity
@Table(name = "report_notification",
        uniqueConstraints = @UniqueConstraint(name = "uk_report_notification_event", columnNames = "event_key"),
        indexes = @Index(name = "idx_report_notification_status", columnList = "status,next_attempt_at"))
public class ReportNotification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 业务事件标识，幂等键。 */
    @Column(name = "event_key", nullable = false, length = 128)
    private String eventKey;

    @Column(name = "job_id")
    private Long jobId;

    /** PUBLISHED / FAILED / DATA_TIMEOUT */
    @Column(nullable = false, length = 24)
    private String type;

    /** PENDING / SENT / FAILED */
    @Column(nullable = false, length = 16)
    private String status = "PENDING";

    @Column(length = 500)
    private String message;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "next_attempt_at")
    private LocalDateTime nextAttemptAt;

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
