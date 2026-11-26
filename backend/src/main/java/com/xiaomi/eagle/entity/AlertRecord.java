package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 预警记录（差评扎堆 → 通知 → 质量核实 → 研发排查 闭环）。 */
@Getter
@Setter
@Entity
@Table(name = "fact_alert_record", indexes = @Index(name = "idx_alert_created", columnList = "created_at"),
        uniqueConstraints = @UniqueConstraint(name = "uk_alert_event",
                columnNames = {"rule_id", "dimension", "target_name", "window_start", "window_end"}))
public class AlertRecord {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "rule_id")
    private Long ruleId;

    @Column(name = "rule_name", length = 128)
    private String ruleName;

    @Column(nullable = false, length = 32)
    private String dimension;

    /** 目标名称（品类名 / 机型名 / 标签名） */
    @Column(name = "target_name", length = 128)
    private String targetName;

    @Column(name = "metric_name", length = 64)
    private String metricName;

    @Column(name = "metric_value")
    private Double metricValue;

    @Column(name = "threshold_value")
    private Double threshold;

    @Column(nullable = false, length = 16)
    private String level;

    @Column(length = 512)
    private String message;

    @Column(length=32) private String alertType = "REPUTATION";
    @Column(length=64) private String owner;
    // 触发时的指标快照 / 规则快照（JSON）：必须 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 上是 tinytext(255B)，
    // 快照一超就被截断，事后复盘拿到的是坏 JSON；见 db/20261126-schema-align.sql。
    @Column(name = "fact_snapshot", columnDefinition = "LONGTEXT") private String factSnapshot;
    @Column(name = "rule_snapshot", columnDefinition = "LONGTEXT") private String ruleSnapshot;
    private java.time.LocalDate windowStart;
    private java.time.LocalDate windowEnd;
    @Version @Column(nullable=false,columnDefinition="bigint default 0") private long version;

    /** NEW / PROCESSING / RESOLVED / DISMISSED；兼容历史ACK/CLOSED */
    @Column(nullable = false, length = 16)
    private String status = "NEW";

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "handled_at")
    private LocalDateTime handledAt;

    @Column(name = "handled_by", length = 64)
    private String handledBy;

    @Column(name = "handle_note", length = 512)
    private String handleNote;
}
