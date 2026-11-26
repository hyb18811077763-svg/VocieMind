package com.xiaomi.eagle.ai.v2.spring;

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

    Optional<AiRequestEntity> findByOwnerHashAndRequestId(String ownerHash, String requestId);

    Optional<AiRequestEntity> findFirstByOwnerHashAndSessionIdAndStatusInOrderByCreatedAtAsc(
            String ownerHash, String sessionId, Collection<String> statuses);

    List<AiRequestEntity> findByStatusOrderByCreatedAtAsc(String status, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.status = 'RUNNING', r.startedAt = :startedAt, "
            + "r.attempts = r.attempts + 1 where r.id = :id and r.status = 'PENDING'")
    int markRunning(@Param("id") String id, @Param("startedAt") Instant startedAt);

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
            + "r.finishedAt = :finishedAt where r.id = :id and r.status in ('PENDING', 'RUNNING')")
    int cancel(@Param("id") String id, @Param("errorCode") String errorCode, @Param("reason") String reason,
               @Param("modelCalls") Integer modelCalls, @Param("toolCalls") Integer toolCalls,
               @Param("finishedAt") Instant finishedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AiRequestEntity r set r.snapshotVersion = :version where r.id = :id")
    int pinSnapshot(@Param("id") String id, @Param("version") String version);
}
