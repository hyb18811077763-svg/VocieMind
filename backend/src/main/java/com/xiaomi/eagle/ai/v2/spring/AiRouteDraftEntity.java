package com.xiaomi.eagle.ai.v2.spring;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * 补参草案的 MySQL 副本：Redis 不可用时的降级落点。
 *
 * <p>session_id 唯一：一个会话同时只有一份草案，新草案覆盖旧的（版本号递增），
 * 避免「上一轮的候选还能被这一轮领走」。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_v2_route_draft",
        uniqueConstraints = @UniqueConstraint(name = "uk_ai_v2_draft_session", columnNames = "session_id"))
public class AiRouteDraftEntity {

    @Id
    @Column(name = "draft_id", length = 36)
    private String draftId;

    @Column(name = "session_id", length = 36, nullable = false)
    private String sessionId;

    @Column(nullable = false)
    private long version;

    /**
     * 与 ai_v2_request.question 同源同宽：TEXT。写成 varchar(2000) 会出现
     * 「请求表存下了、草案表插不进去」的半截状态。列类型见 db/20261126-schema-align.sql。
     */
    @Column(columnDefinition = "TEXT")
    private String question;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "intent_json", columnDefinition = "LONGTEXT")
    private String intentJson;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "missing_fields_json", columnDefinition = "LONGTEXT")
    private String missingFieldsJson;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "candidates_json", columnDefinition = "LONGTEXT")
    private String candidatesJson;

    @Column(name = "follow_ups", nullable = false)
    private int followUps;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;
}
