package com.xiaomi.eagle.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;

import java.time.Instant;

/** 会话消息：role=USER/ASSISTANT，内容整段 JSON，便于前端恢复原样渲染。 */
@Data
@Entity
@Table(name = "ai_conversation_message",
        uniqueConstraints = @UniqueConstraint(name = "uk_ai_msg",
                columnNames = {"conversation_id", "request_id", "role"}),
        indexes = @Index(name = "idx_ai_msg_conv", columnList = "conversation_id, created_at"))
public class AiConversationMessage {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "conversation_id", length = 36, nullable = false)
    private String conversationId;

    @Column(name = "request_id", length = 64, nullable = false)
    private String requestId;

    @Column(length = 16, nullable = false)
    private String role;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "content_json", columnDefinition = "LONGTEXT")
    private String contentJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
