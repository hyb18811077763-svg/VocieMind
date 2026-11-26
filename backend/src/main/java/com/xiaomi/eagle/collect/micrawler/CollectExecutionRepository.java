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

/** 员工执行记录仓储。 */
@Transactional // 条件更新必须自带事务：消费者/轮询线程调用时没有外层事务
public interface CollectExecutionRepository extends JpaRepository<CollectExecution, Long> {

    Optional<CollectExecution> findByTaskIdAndExecutionVersion(Long taskId, Integer executionVersion);

    /** 最近一轮执行记录：恢复/对账只关心当前版本。 */
    Optional<CollectExecution> findFirstByTaskIdOrderByExecutionVersionDesc(Long taskId);

    List<CollectExecution> findByTaskIdOrderByExecutionVersionAsc(Long taskId);

    /**
     * 租约已过期仍停在 RUNNING 的执行记录：员工崩溃/被杀的信号。
     *
     * <p>老板侧恢复服务靠它发现「任务被领取了但没人再干活」，租约未过期的不动，
     * 避免和正在跑的员工打架。
     */
    List<CollectExecution> findByStatusAndLeaseUntilBeforeOrderByIdAsc(
            String status, LocalDateTime before, Pageable pageable);

    /**
     * 接管：只有「RUNNING 且租约过期」的执行记录能被接管，接管时执行代次 +1。
     *
     * <p>代次是旧执行者的围栏：它完成时带的还是旧代次，条件更新会落空，
     * 于是不能覆盖接管者的结果。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectExecution e set e.status = 'RUNNING', e.attempts = e.attempts + 1, "
            + "e.generation = e.generation + 1, e.eventId = :eventId, e.heartbeatAt = :now, "
            + "e.leaseUntil = :leaseUntil, e.finishedAt = null "
            + "where e.id = :id and e.executionVersion = :version and e.status = 'RUNNING' and "
            + "(e.heartbeatAt <= :staleBefore or e.leaseUntil is null or e.leaseUntil <= :now)")
    int takeover(@Param("id") Long id, @Param("version") Integer version, @Param("eventId") String eventId,
                 @Param("now") LocalDateTime now, @Param("staleBefore") LocalDateTime staleBefore,
                 @Param("leaseUntil") LocalDateTime leaseUntil);

    /**
     * 条件提交：只有「仍是 RUNNING 且代次未变」的执行者能写终态。
     *
     * <p>返回 0 表示执行权已被接管或任务已结束，调用方不得再发布结果。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectExecution e set e.status = :status, e.resultKey = :resultKey, "
            + "e.message = :message, e.heartbeatAt = :now, e.finishedAt = :now "
            + "where e.id = :id and e.executionVersion = :version and e.generation = :generation "
            + "and e.status = 'RUNNING'")
    int finishOwned(@Param("id") Long id, @Param("version") Integer version,
                    @Param("generation") int generation,
                    @Param("status") String status, @Param("resultKey") String resultKey,
                    @Param("message") String message, @Param("now") LocalDateTime now);

    /** 续租：只有本人代次能续，续不上说明已被接管。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectExecution e set e.heartbeatAt = :now, e.leaseUntil = :leaseUntil "
            + "where e.id = :id and e.executionVersion = :version and e.generation = :generation "
            + "and e.status = 'RUNNING'")
    int renewLease(@Param("id") Long id, @Param("version") Integer version,
                   @Param("generation") int generation,
                   @Param("now") LocalDateTime now, @Param("leaseUntil") LocalDateTime leaseUntil);
}
