package com.xiaomi.eagle.ai.context;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

public interface AiConversationSummaryRepository extends JpaRepository<AiConversationSummaryEntity, String> {

    /**
     * 版本条件更新：只有读到的 summaryVersion 仍是当前版本时才推进水位。
     * 并发收尾时后写者返回 0，由调用方重读后重试，绝不回退已覆盖的消息。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiConversationSummaryEntity s set s.coveredMessageId = :covered, "
            + "s.summaryText = :text, s.summaryVersion = :nextVersion, "
            + "s.reviewedMessages = :reviewed, s.updatedAt = :now "
            + "where s.conversationId = :conversationId and s.summaryVersion = :expectedVersion")
    int updateIfVersion(@Param("conversationId") String conversationId,
                        @Param("expectedVersion") long expectedVersion,
                        @Param("nextVersion") long nextVersion,
                        @Param("covered") String coveredMessageId,
                        @Param("text") String summaryText,
                        @Param("reviewed") int reviewedMessages,
                        @Param("now") Instant now);
}
