package com.xiaomi.eagle.ai.v2.spring;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AiRequestEntityRepository extends JpaRepository<AiRequestEntity, String> {

    Page<AiRequestEntity> findByOwnerHashOrderByCreatedAtDescIdDesc(String ownerHash, Pageable page);

    @Query("select r.status as state, count(r) as total from AiRequestEntity r "
            + "where r.ownerHash = :owner and r.createdAt >= :since group by r.status")
    List<RunCount> countRunsByState(@Param("owner") String owner, @Param("since") Instant since);

    interface RunCount {
        String getState();

        Long getTotal();
    }

    Optional<AiRequestEntity> findByOwnerHashAndRequestId(String ownerHash, String requestId);

    Optional<AiRequestEntity> findFirstByOwnerHashAndSessionIdAndStatusInOrderByCreatedAtAsc(
            String ownerHash, String sessionId, Collection<String> statuses);

    List<AiRequestEntity> findByStatusOrderByCreatedAtAsc(String status, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = 'RUNNING', r.startedAt = :startedAt, "
            + "r.attempts = r.attempts + 1 where r.id = :id and r.status = 'PENDING'")
    int markRunning(@Param("id") String id, @Param("startedAt") Instant startedAt);

    /** 原子领取：只有 PENDING 能成功，同时写入执行者与租约，attempts 作为执行代次。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = 'RUNNING', r.workerId = :workerId, "
            + "r.leaseExpiresAt = :leaseUntil, r.startedAt = :now, r.attempts = r.attempts + 1 "
            + "where r.id = :id and r.status = 'PENDING'")
    int claim(@Param("id") String id, @Param("workerId") String workerId,
              @Param("now") Instant now, @Param("leaseUntil") Instant leaseUntil);

    /**
     * 续租：同一 worker/代次且原租约在数据库当前时刻仍有效（严格大于）才成功。
     * 条件里用 CURRENT_TIMESTAMP 而不是应用预采样时间，避免行锁等待后拿旧时间样本复活过期租约。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.leaseExpiresAt = :leaseUntil "
            + "where r.id = :id and r.status = 'RUNNING' and r.workerId = :workerId "
            + "and r.attempts = :generation and r.leaseExpiresAt is not null "
            + "and r.leaseExpiresAt > CURRENT_TIMESTAMP and :leaseUntil > CURRENT_TIMESTAMP")
    int renew(@Param("id") String id, @Param("workerId") String workerId,
              @Param("generation") int generation, @Param("leaseUntil") Instant leaseUntil);

    /** 持有者终态：worker/代次任一不匹配都写不进去，阻止旧执行者覆盖新结果。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = :state, r.errorCode = :errorCode, "
            + "r.reason = :reason, r.answerJson = :answerJson, r.modelCalls = :modelCalls, "
            + "r.toolCalls = :toolCalls, r.finishedAt = :finishedAt, r.workerId = null, "
            + "r.leaseExpiresAt = null where r.id = :id and r.status = 'RUNNING' "
            + "and r.workerId = :workerId and r.attempts = :generation "
            + "and r.leaseExpiresAt is not null and r.leaseExpiresAt > CURRENT_TIMESTAMP")
    int finishClaimed(@Param("id") String id, @Param("workerId") String workerId,
                      @Param("generation") int generation, @Param("state") String state,
                      @Param("errorCode") String errorCode, @Param("reason") String reason,
                      @Param("answerJson") String answerJson, @Param("modelCalls") Integer modelCalls,
                      @Param("toolCalls") Integer toolCalls, @Param("finishedAt") Instant finishedAt);

    /** 过期回收：只处理有租约且已过期的 RUNNING；CAS 成功者才能发 INTERRUPTED 终态。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = 'FAILED', r.errorCode = :errorCode, "
            + "r.reason = :reason, r.finishedAt = :now, r.workerId = null, r.leaseExpiresAt = null "
            + "where r.id = :id and r.status = 'RUNNING' and r.leaseExpiresAt is not null "
            + "and r.leaseExpiresAt <= :now")
    int reclaimExpired(@Param("id") String id, @Param("now") Instant now,
                       @Param("errorCode") String errorCode, @Param("reason") String reason);

    @Query("select r from AiRequestEntity r where r.status = 'RUNNING' "
            + "and r.leaseExpiresAt is not null and r.leaseExpiresAt <= :now "
            + "order by r.leaseExpiresAt asc")
    List<AiRequestEntity> findExpiredRunning(@Param("now") Instant now, Pageable pageable);

    @Query("select r from AiRequestEntity r where r.status = 'PENDING' order by r.createdAt asc")
    List<AiRequestEntity> findDispatchablePending(Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = :state, r.errorCode = :errorCode, r.reason = :reason, "
            + "r.answerJson = :answerJson, r.modelCalls = :modelCalls, r.toolCalls = :toolCalls, "
            + "r.finishedAt = :finishedAt where r.id = :id and r.status = 'RUNNING'")
    int finish(@Param("id") String id, @Param("state") String state, @Param("errorCode") String errorCode,
               @Param("reason") String reason, @Param("answerJson") String answerJson,
               @Param("modelCalls") Integer modelCalls, @Param("toolCalls") Integer toolCalls,
               @Param("finishedAt") Instant finishedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = 'CANCELLED', r.errorCode = :errorCode, r.reason = :reason, "
            + "r.answerJson = null, r.modelCalls = :modelCalls, r.toolCalls = :toolCalls, "
            + "r.finishedAt = :finishedAt, r.workerId = null, r.leaseExpiresAt = null "
            + "where r.id = :id and r.status in ('PENDING', 'RUNNING')")
    int cancel(@Param("id") String id, @Param("errorCode") String errorCode, @Param("reason") String reason,
               @Param("modelCalls") Integer modelCalls, @Param("toolCalls") Integer toolCalls,
               @Param("finishedAt") Instant finishedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.snapshotVersion = :version where r.id = :id")
    int pinSnapshot(@Param("id") String id, @Param("version") String version);
}
