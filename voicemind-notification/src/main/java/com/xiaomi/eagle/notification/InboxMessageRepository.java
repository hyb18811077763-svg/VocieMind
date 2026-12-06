package com.xiaomi.eagle.notification;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface InboxMessageRepository extends JpaRepository<InboxMessageEntity, Long> {

    List<InboxMessageEntity> findByReceiverUserIdOrderByCreatedAtDesc(String receiverUserId, Pageable pageable);

    long countByReceiverUserIdAndReadStatusFalse(String receiverUserId);

    Optional<InboxMessageEntity> findByReportVersionIdAndReceiverUserId(Long reportVersionId, String receiverUserId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update InboxMessageEntity m set m.readStatus = true, m.readAt = :now "
            + "where m.id = :id and m.receiverUserId = :user and m.readStatus = false")
    @Transactional
    int markRead(@Param("id") Long id, @Param("user") String user, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update InboxMessageEntity m set m.readStatus = true, m.readAt = :now "
            + "where m.receiverUserId = :user and m.readStatus = false")
    @Transactional
    int markAllRead(@Param("user") String user, @Param("now") LocalDateTime now);
}
