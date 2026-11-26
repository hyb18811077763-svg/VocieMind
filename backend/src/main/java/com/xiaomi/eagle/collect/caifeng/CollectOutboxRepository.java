package com.xiaomi.eagle.collect.caifeng;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 派发 Outbox 仓储。 */
@Transactional // 条件更新必须自带事务：消费者/轮询线程调用时没有外层事务
public interface CollectOutboxRepository extends JpaRepository<CollectOutbox, Long> {

    List<CollectOutbox> findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            String status, LocalDateTime at, Pageable pageable);

    Optional<CollectOutbox> findByEventId(String eventId);

    long countByTaskIdAndStatus(Long taskId, String status);

    /** 认领：条件更新为 SENDING，抢到的人才能发送，多实例不会重复投递。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectOutbox o set o.status = 'SENDING' where o.id = :id and o.status = 'PENDING'")
    int claim(@Param("id") Long id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectOutbox o set o.status = 'SENT', o.sentAt = :now, o.lastError = null where o.id = :id")
    int markSent(@Param("id") Long id, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectOutbox o set o.status = 'PENDING', o.attempts = o.attempts + 1, "
            + "o.nextAttemptAt = :next, o.lastError = :error where o.id = :id")
    int markRetry(@Param("id") Long id, @Param("next") LocalDateTime next, @Param("error") String error);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectOutbox o set o.status = 'FAILED', o.attempts = o.attempts + 1, "
            + "o.lastError = :error where o.id = :id")
    int markFailed(@Param("id") Long id, @Param("error") String error);

    /** 进程崩溃后遗留的 SENDING 记录，超时后回收成 PENDING。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectOutbox o set o.status = 'PENDING' where o.status = 'SENDING' and o.nextAttemptAt <= :at")
    int reclaimStale(@Param("at") LocalDateTime at);
}
