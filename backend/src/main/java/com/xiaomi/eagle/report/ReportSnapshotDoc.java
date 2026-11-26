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

import java.time.LocalDateTime;

/**
 * 不可变数据快照文档（关系库兜底实现）。
 *
 * <p>语义与 MongoDB 版本一致：以 {@code docId} 为主键只写一次；
 * 同一 ID 再次写入时只允许「摘要相同」的幂等重放，摘要不同即视为冲突，
 * 防止同一报告版本被换掉底层数据。
 */
@Getter
@Setter
@Entity
@Table(name = "report_snapshot_doc",
        uniqueConstraints = @UniqueConstraint(name = "uk_report_snapshot_doc", columnNames = "doc_id"))
public class ReportSnapshotDoc {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "doc_id", nullable = false, length = 160)
    private String docId;

    @Column(nullable = false, length = 64)
    private String sha256;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String body;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
