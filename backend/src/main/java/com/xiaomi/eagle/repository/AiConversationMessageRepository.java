package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AiConversationMessage;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 消息仓库：最近 N 条倒序读取，翻页用 (createdAt,id) 双游标，避免同毫秒消息重漏。 */
public interface AiConversationMessageRepository extends JpaRepository<AiConversationMessage, String> {

    /** 最近消息：先倒序取 N 条，调用方再反转为正序展示。 */
    List<AiConversationMessage> findByConversationIdOrderByCreatedAtDescIdDesc(String conversationId,
                                                                              Pageable pageable);

    /** 游标之前（更早）的最近 N 条，仍按倒序返回。 */
    @Query("""
            select m from AiConversationMessage m
             where m.conversationId = :conversationId
               and (m.createdAt < :createdAt or (m.createdAt = :createdAt and m.id < :id))
             order by m.createdAt desc, m.id desc
            """)
    List<AiConversationMessage> findBeforeCursor(@Param("conversationId") String conversationId,
                                                 @Param("createdAt") Instant createdAt,
                                                 @Param("id") String id,
                                                 Pageable pageable);

    Optional<AiConversationMessage> findFirstByConversationIdAndRequestIdAndRole(
            String conversationId, String requestId, String role);

    List<AiConversationMessage> findByConversationIdAndRequestIdOrderByCreatedAtAsc(
            String conversationId, String requestId);
}
