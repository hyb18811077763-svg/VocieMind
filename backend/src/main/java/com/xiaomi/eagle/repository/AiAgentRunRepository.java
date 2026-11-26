package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AiAgentRun;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 运行记录仓库：幂等键查重、终态条件更新、按时间范围统计。 */
public interface AiAgentRunRepository extends JpaRepository<AiAgentRun, String> {

    Optional<AiAgentRun> findByOwnerHashAndRequestId(String ownerHash, String requestId);

    Optional<AiAgentRun> findByIdAndOwnerHash(String id, String ownerHash);

    Page<AiAgentRun> findByOwnerHashOrderByStartedAtDescIdDesc(String ownerHash, Pageable pageable);

    List<AiAgentRun> findByOwnerHashAndStartedAtAfterOrderByStartedAtDescIdDesc(String ownerHash, Instant from);

    List<AiAgentRun> findByStateAndStartedAtAfter(String state, Instant after);

    List<AiAgentRun> findByConversationIdAndState(String conversationId, String state);

    /** 最近成功轮次：历史摘要只取 SUCCEEDED，失败轮不与下一轮拼接。 */
    List<AiAgentRun> findByConversationIdAndStateOrderByStartedAtDescIdDesc(String conversationId,
                                                                           String state, Pageable pageable);

    @Query("select count(r) from AiAgentRun r where r.ownerHash = :owner and r.startedAt >= :from")
    long countByOwnerSince(@Param("owner") String owner, @Param("from") Instant from);

    /**
     * 终态条件更新：只有仍为 RUNNING 的行才会被改写，返回受影响行数。
     * 成功/取消/失败三方竞态下，先提交者胜出，后到者拿到 0 行且不得再写成功消息。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AiAgentRun r set r.state = :state, r.finishedAt = :finishedAt,
                   r.elapsedMs = :elapsedMs, r.answerJson = :answerJson, r.provider = :provider,
                   r.modelCalls = :modelCalls, r.toolCalls = :toolCalls,
                   r.toolTraceJson = :toolTraceJson, r.fallbackReason = :fallbackReason,
                   r.errorCode = :errorCode, r.inputTokens = :inputTokens,
                   r.outputTokens = :outputTokens, r.version = r.version + 1
             where r.ownerHash = :owner and r.requestId = :requestId and r.state = 'RUNNING'
            """)
    int finishIfRunning(@Param("owner") String owner,
                        @Param("requestId") String requestId,
                        @Param("state") String state,
                        @Param("finishedAt") Instant finishedAt,
                        @Param("elapsedMs") Long elapsedMs,
                        @Param("answerJson") String answerJson,
                        @Param("provider") String provider,
                        @Param("modelCalls") Integer modelCalls,
                        @Param("toolCalls") Integer toolCalls,
                        @Param("toolTraceJson") String toolTraceJson,
                        @Param("fallbackReason") String fallbackReason,
                        @Param("errorCode") String errorCode,
                        @Param("inputTokens") Integer inputTokens,
                        @Param("outputTokens") Integer outputTokens);
}
