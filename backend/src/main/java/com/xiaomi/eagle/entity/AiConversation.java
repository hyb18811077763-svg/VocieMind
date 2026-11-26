package com.xiaomi.eagle.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Data;

import java.time.Instant;
import java.time.LocalDate;

/**
 * AI 会话：归属用匿名 cookie 的哈希，UUID 只是标识、不是权限。
 * 删除采用软删除，保留审计但不可再发消息。
 */
@Data
@Entity
@Table(name = "ai_conversation")
public class AiConversation {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "owner_hash", length = 64, nullable = false)
    private String ownerHash;

    @Column(length = 80)
    private String title;

    @Column(name = "dataset_version", length = 64)
    private String datasetVersion;

    @Column(name = "business_date")
    private LocalDate businessDate;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "context_json", columnDefinition = "LONGTEXT")
    private String contextJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Version
    private long version;
}
