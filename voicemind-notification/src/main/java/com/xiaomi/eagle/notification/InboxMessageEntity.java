package com.xiaomi.eagle.notification;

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

@Getter
@Setter
@Entity
@Table(name = "notify_inbox_message",
        uniqueConstraints = @UniqueConstraint(name = "uk_notify_inbox_ver_user",
                columnNames = {"report_version_id", "receiver_user_id"}),
        indexes = @Index(name = "idx_notify_inbox_user_read",
                columnList = "receiver_user_id,read_status,created_at"))
public class InboxMessageEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 128)
    private String eventId;

    @Column(name = "report_id", nullable = false)
    private Long reportId;

    @Column(name = "report_version_id", nullable = false)
    private Long reportVersionId;

    @Column(name = "report_type", nullable = false, length = 24)
    private String reportType;

    @Column(nullable = false, length = 24)
    private String mode;

    @Column(name = "report_scope_ref", nullable = false, length = 255)
    private String reportScopeRef;

    @Column(name = "receiver_user_id", nullable = false, length = 128)
    private String receiverUserId;

    @Column(nullable = false, length = 255)
    private String title;

    @Column(length = 500)
    private String summary;

    @Column(name = "read_status", nullable = false)
    private boolean readStatus;

    @Column(name = "read_at")
    private LocalDateTime readAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
