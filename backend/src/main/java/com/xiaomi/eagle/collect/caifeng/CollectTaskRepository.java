package com.xiaomi.eagle.collect.caifeng;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** 任务仓储：所有状态流转都用条件更新，避免并发重复派发。 */
@Transactional // 条件更新必须自带事务：消费者/轮询线程调用时没有外层事务
public interface CollectTaskRepository extends JpaRepository<CollectTask, Long> {

    List<CollectTask> findByBatchIdOrderByIdAsc(Long batchId);

    Optional<CollectTask> findByBatchIdAndClientKey(Long batchId, String clientKey);

    List<CollectTask> findByDependsOnTaskIdAndStatus(Long dependsOnTaskId, String status);

    long countByBatchIdAndStatus(Long batchId, String status);

    long countByBatchIdAndStatusIn(Long batchId, List<String> statuses);

    /** 派发：只有 PENDING 能变 DISPATCHED，返回 0 表示已被别人派发。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'DISPATCHED', t.eventId = :eventId, "
            + "t.attempt = t.attempt + 1, t.dispatchedAt = :now "
            + "where t.id = :id and t.status = 'PENDING'")
    int markDispatched(@Param("id") Long id, @Param("eventId") String eventId, @Param("now") LocalDateTime now);

    /** 派发彻底失败（重试耗尽）。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'FAILED', t.errorCode = :code, t.errorMessage = :message, "
            + "t.finishedAt = :now where t.id = :id and t.status in ('PENDING','DISPATCHED')")
    int markDispatchFailed(@Param("id") Long id, @Param("code") String code,
                           @Param("message") String message, @Param("now") LocalDateTime now);

    /** 员工开始执行。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'RUNNING', t.startedAt = :now "
            + "where t.id = :id and t.status in ('DISPATCHED','RUNNING')")
    int markRunning(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 重新派发：员工崩溃后由老板侧恢复服务触发。
     *
     * <p>只改非终态任务，返回 0 表示任务已经终态（此时不能再发消息，否则就是给已结束的任务
     * 制造迟到结果）。attempt 一并 +1，便于在任务详情里看到「重派过几次」。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'DISPATCHED', t.eventId = :eventId, "
            + "t.attempt = t.attempt + 1, t.dispatchedAt = :now "
            + "where t.id = :id and t.status in ('DISPATCHED','RUNNING')")
    int markRedispatched(@Param("id") Long id, @Param("eventId") String eventId, @Param("now") LocalDateTime now);

    /** 前置任务失败：后继任务标记为不可执行，并写清原因。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'BLOCKED', t.errorCode = :code, t.errorMessage = :message, "
            + "t.finishedAt = :now where t.id = :id and t.status = 'PENDING'")
    int markBlocked(@Param("id") Long id, @Param("code") String code,
                    @Param("message") String message, @Param("now") LocalDateTime now);

    /** 归档完成后写终态。并发重复消息只会有一条生效，返回 0 表示已经终态。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = :status, t.resultKey = :resultKey, "
            + "t.archivedComments = :comments, t.archivedProducts = :products, "
            + "t.errorCode = :code, t.errorMessage = :message, t.finishedAt = :now "
            + "where t.id = :id and t.status <> 'SUCCESS' and t.status <> 'PARTIAL' "
            + "and t.status <> 'FAILED' and t.status <> 'BLOCKED'")
    int markFinished(@Param("id") Long id, @Param("status") String status, @Param("resultKey") String resultKey,
                     @Param("comments") int comments, @Param("products") int products,
                     @Param("code") String code, @Param("message") String message, @Param("now") LocalDateTime now);

    /** 批次内指定状态的任务，供对账与汇总使用。 */
    List<CollectTask> findByBatchIdAndStatusIn(Long batchId, Collection<String> statuses);

    /**
     * 非终态且创建时间早于给定时刻的任务：老板侧对账的输入。
     *
     * <p>按创建时间而不是更新时间判断：任务没有任何「心跳」字段，
     * 用创建时间 + 截止时间即可覆盖「员工结果永远送不回来」的场景。
     */
    List<CollectTask> findByStatusInAndCreatedAtLessThanEqualOrderByIdAsc(
            Collection<String> statuses, LocalDateTime before, Pageable pageable);

    /** 已派发且派发时间早于给定时刻的任务：恢复服务用来发现「派出去了但没人领」。 */
    List<CollectTask> findByStatusInAndDispatchedAtLessThanEqualOrderByIdAsc(
            Collection<String> statuses, LocalDateTime before, Pageable pageable);

    /** 某范围某天的任务：历史证据回填、补偿核对范围都用它。 */
    List<CollectTask> findByScopeKeyAndBizDateOrderByIdAsc(String scopeKey, LocalDate bizDate);

    /** 待补偿候选：终态失败且没有后继补偿在跑。 */
    List<CollectTask> findByStatusOrderByIdAsc(String status);

    List<CollectTask> findByStatusOrderByIdDesc(String status, Pageable pageable);

    /**
     * 人工补偿：把版本 +1 并重新排队。
     *
     * <p>条件里必须同时匹配「原失败终态」和「预期版本」：并发补偿时只有一个能命中，
     * 另一个返回 0 —— 这就是「并发补偿只有一次生效」的实现方式，不靠内存锁。
     * 同时清空本次失败的错误信息与结果标识，attempt 归零重新计自动重试额度。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'PENDING', t.executionVersion = t.executionVersion + 1, "
            + "t.attempt = 0, t.errorCode = null, t.errorMessage = null, t.resultKey = null, "
            + "t.archivedComments = 0, t.archivedProducts = 0, t.finishedAt = null, "
            + "t.eventId = null, t.startedAt = null "
            + "where t.id = :id and t.executionVersion = :expectedVersion "
            + "and t.status in ('FAILED','BLOCKED')")
    int compensate(@Param("id") Long id, @Param("expectedVersion") int expectedVersion);

    /** 补偿后重新派发（PENDING → DISPATCHED），与首次派发同一套条件更新语义。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectTask t set t.status = 'DISPATCHED', t.eventId = :eventId, "
            + "t.attempt = t.attempt + 1, t.dispatchedAt = :now where t.id = :id and t.status = 'PENDING'")
    int markCompensatedDispatched(@Param("id") Long id, @Param("eventId") String eventId,
                                  @Param("now") LocalDateTime now);

    long countByStatusIn(Collection<String> statuses);
}
