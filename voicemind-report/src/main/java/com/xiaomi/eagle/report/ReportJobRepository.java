package com.xiaomi.eagle.report;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ReportJobRepository extends JpaRepository<ReportJob, Long> {

    Optional<ReportJob> findByReportTypeAndBizDateAndScopeKey(String reportType, LocalDate bizDate, String scopeKey);

    /**
     * 领取任务：只有「待处理/等待数据且到达重试时间」或「租约已过期的运行中」可以被领走。
     *
     * <p>用一条带条件的 UPDATE 做原子领取，两个实例同时抢只会有一个拿到 1 行；
     * 这也是「同一业务键并发提交只启动一次」在 worker 侧的保证。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.status = 'RUNNING', j.stage = 'CHECKING_DATA', j.leaseOwner = :owner, "
            + "j.leaseUntil = :until, j.attempts = j.attempts + 1, j.updatedAt = :now "
            + "where j.id = :id "
            + "and (j.status in ('PENDING', 'WAITING_DATA') "
            + "     or (j.status = 'RUNNING' and (j.leaseUntil is null or j.leaseUntil < :now))) "
            + "and (j.nextAttemptAt is null or j.nextAttemptAt <= :now)")
    @Transactional
    int claim(@Param("id") Long id, @Param("owner") String owner,
              @Param("until") LocalDateTime until, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.leaseUntil = :until, j.updatedAt = :now "
            + "where j.id = :id and j.leaseOwner = :owner and j.status = 'RUNNING'")
    @Transactional
    int renewLease(@Param("id") Long id, @Param("owner") String owner,
                   @Param("until") LocalDateTime until, @Param("now") LocalDateTime now);

    /**
     * 终态写入带栅栏：只有当前租约持有者能改状态。
     * 旧执行者迟到返回时 {@code leaseOwner} 已经变了，更新 0 行，不会覆盖新执行者的结果。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.status = :status, j.stage = :stage, j.errorCode = :code, "
            + "j.errorMessage = :message, j.nextAttemptAt = :next, j.waitStartedAt = :waitStartedAt, "
            + "j.leaseOwner = null, j.leaseUntil = null, j.updatedAt = :now "
            + "where j.id = :id and j.leaseOwner = :owner")
    @Transactional
    int finish(@Param("id") Long id, @Param("owner") String owner,
               @Param("status") String status, @Param("stage") String stage,
               @Param("code") String code, @Param("message") String message,
               @Param("next") LocalDateTime next, @Param("waitStartedAt") LocalDateTime waitStartedAt,
               @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.status = 'PUBLISHED', j.stage = :stage, j.currentVersionId = :versionId, "
            + "j.errorCode = null, j.errorMessage = null, "
            + "j.leaseOwner = null, j.leaseUntil = null, j.updatedAt = :now "
            + "where j.id = :id and j.leaseOwner = :owner")
    @Transactional
    int markPublished(@Param("id") Long id, @Param("owner") String owner, @Param("stage") String stage,
                      @Param("versionId") Long versionId, @Param("now") LocalDateTime now);

    /** 到期任务：待处理 / 等待数据到点 / 租约过期的运行中。 */
    @Query("select j.id from ReportJob j where "
            + "(j.status in ('PENDING', 'WAITING_DATA') and (j.nextAttemptAt is null or j.nextAttemptAt <= :now)) "
            + "or (j.status = 'RUNNING' and j.leaseUntil is not null and j.leaseUntil < :now) "
            + "order by j.id")
    List<Long> findDueIds(@Param("now") LocalDateTime now, Pageable pageable);

    /**
     * XXL-JOB 接管自动周报等待巡检后，本地 Worker 仅处理 PENDING 任务、非 WEEKLY 的等待任务以及租约过期的异常恢复任务，
     * 避免本地 Worker 与 XXL-JOB {@code voicemindWeeklyReadinessJob} 双重扫描同一批 WAITING_DATA 周报。
     */
    @Query("select j.id from ReportJob j where "
            + "(j.status = 'PENDING' and (j.nextAttemptAt is null or j.nextAttemptAt <= :now)) "
            + "or (j.status = 'WAITING_DATA' and j.reportType <> 'WEEKLY' and (j.nextAttemptAt is null or j.nextAttemptAt <= :now)) "
            + "or (j.status = 'RUNNING' and j.leaseUntil is not null and j.leaseUntil < :now) "
            + "order by j.id")
    List<Long> findDueIdsExcludingWeeklyWaiting(@Param("now") LocalDateTime now, Pageable pageable);

    /** 专供 XXL-JOB {@code voicemindWeeklyReadinessJob} 扫描到期的 WAITING_DATA 自动周报任务。 */
    @Query("select j.id from ReportJob j where "
            + "j.status = 'WAITING_DATA' and j.reportType = 'WEEKLY' "
            + "and (j.nextAttemptAt is null or j.nextAttemptAt <= :now) "
            + "order by j.id")
    List<Long> findDueWeeklyWaitingIds(@Param("now") LocalDateTime now, Pageable pageable);

    List<ReportJob> findByReportTypeAndBizDateOrderByIdAsc(String reportType, LocalDate bizDate);

    /** 周期幂等：同一报表类型 + 范围 + 周期只允许一个业务任务。 */

    Optional<ReportJob> findFirstByReportTypeAndScopeKeyAndPeriodKeyOrderByIdDesc(String reportType,
                                                                                 String scopeKey,
                                                                                 String periodKey);


    /** 等待复查计数 +1：只有当前租约持有者能记，超限由调用方判 FAILED。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.waitChecks = j.waitChecks + 1, j.updatedAt = :now "
            + "where j.id = :id and j.leaseOwner = :owner")
    @Transactional
    int bumpWaitCheck(@Param("id") Long id, @Param("owner") String owner, @Param("now") LocalDateTime now);

    /**
     * 冻结 AI 配置版本：只在第一次领取时写入，后续重试/接管都不覆盖。
     * 条件里带 {@code aiConfigSnapshot is null}，两个执行者同时写只有一个生效。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.aiConfigSnapshot = :snapshot, j.aiConfigVersion = :version, "
            + "j.updatedAt = :now where j.id = :id and j.leaseOwner = :owner "
            + "and j.aiConfigSnapshot is null")
    @Transactional
    int freezeAiConfig(@Param("id") Long id, @Param("owner") String owner,
                       @Param("snapshot") String snapshot, @Param("version") String version,
                       @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportJob j set j.lastRunId = :runId, j.updatedAt = :now "
            + "where j.id = :id and j.leaseOwner = :owner")
    @Transactional
    int updateLastRunId(@Param("id") Long id, @Param("owner") String owner,
                        @Param("runId") String runId, @Param("now") LocalDateTime now);
}