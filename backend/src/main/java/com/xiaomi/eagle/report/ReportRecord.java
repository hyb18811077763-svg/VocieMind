package com.xiaomi.eagle.report;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 业务记录：一份「日报」的稳定身份，指向当前发布版本。
 *
 * <p>历史页面读的是这里指向的版本，而不是任务的最新执行——所以二次生成失败时旧版仍然可读。
 */
@Getter
@Setter
@Entity
@Table(name = "report_record",
        uniqueConstraints = @UniqueConstraint(name = "uk_report_record",
                columnNames = {"report_type", "biz_date", "scope_key"}))
public class ReportRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "report_type", nullable = false, length = 16)
    private String reportType;

    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    @Column(name = "scope_key", nullable = false, length = 160)
    private String scopeKey;

    /** 当前发布版本指针。 */
    @Column(name = "current_version_id")
    private Long currentVersionId;

    @Column(name = "published_at")
    private LocalDateTime publishedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
