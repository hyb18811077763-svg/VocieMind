package com.xiaomi.eagle.collect.micrawler;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 员工侧结果待发送仓储。 */
@Transactional // 条件更新必须自带事务：消费者/轮询线程调用时没有外层事务
public interface CollectResultOutboxRepository extends JpaRepository<CollectResultOutbox, Long> {

    List<CollectResultOutbox> findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            String status, LocalDateTime at, Pageable pageable);

    List<CollectResultOutbox> findByTaskIdOrderByIdAsc(Long taskId);

    Optional<CollectResultOutbox> findByEventId(String eventId);

    long countByTaskIdAndStatus(Long taskId, String status);

    /** 已经确认送达的结果条数：>0 说明结果至少到达过老板侧一次。 */
    long countByTaskIdAndDeliveredAtNotNull(Long taskId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectResultOutbox o set o.status = 'SENDING' where o.id = :id and o.status = 'PENDING'")
    int claim(@Param("id") Long id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectResultOutbox o set o.status = 'SENT', o.sentAt = :now, o.deliveredAt = :now, "
            + "o.lastError = null where o.id = :id")
    int markSent(@Param("id") Long id, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectResultOutbox o set o.status = 'PENDING', o.attempts = o.attempts + 1, "
            + "o.nextAttemptAt = :next, o.lastError = :error where o.id = :id")
    int markRetry(@Param("id") Long id, @Param("next") LocalDateTime next, @Param("error") String error);

    /**
     * 永久失败：保留结果正文（message 不动）、失败分类与最近错误，供老板侧对账收敛。
     *
     * <p>不再重发，但记录仍在库里，补发器不会删它；老板侧据此把任务判成
     * {@code RESULT_DELIVERY_FAILED} 而不是让它永远停在 RUNNING。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectResultOutbox o set o.status = 'FAILED', o.attempts = o.attempts + 1, "
            + "o.failureClass = :failureClass, o.lastError = :error where o.id = :id")
    int markFailed(@Param("id") Long id, @Param("failureClass") String failureClass, @Param("error") String error);

    /** 人工/对账重放一次：累加重放次数并把状态放回待发送。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectResultOutbox o set o.status = 'PENDING', o.replayCount = o.replayCount + 1, "
            + "o.nextAttemptAt = :next where o.id = :id and o.status = 'FAILED'")
    int replay(@Param("id") Long id, @Param("next") LocalDateTime next);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectResultOutbox o set o.status = 'PENDING' where o.status = 'SENDING' and o.nextAttemptAt <= :at")
    int reclaimStale(@Param("at") LocalDateTime at);
}
