package com.xiaomi.eagle.ai.context;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * 会话滚动摘要：只保存「已被压缩的历史」与覆盖水位，原始消息仍在 ai_conversation_message。
 * 版本号用于并发条件更新，保证两个请求同时收尾时只有一个能推进水位。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_conversation_summary")
public class AiConversationSummaryEntity {

    @Id
    @Column(name = "conversation_id", length = 36)
    private String conversationId;

    @Column(name = "covered_message_id", length = 36)
    private String coveredMessageId;

    @Column(name = "summary_text", columnDefinition = "LONGTEXT")
    private String summaryText;

    @Column(name = "summary_version", nullable = false)
    private long summaryVersion = 1L;

    @Column(name = "reviewed_messages", nullable = false)
    private int reviewedMessages;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
