package com.xiaomi.eagle.report;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 文件任务仓储：领取、候选对象、终态全部是「带条件的 UPDATE」。
 *
 * <p>状态机不靠应用层 if 判断串起来，而是让数据库决定谁赢：
 * 领取时的状态条件保证同一时刻只有一个执行者；终态写入的 {@code execution_token}
 * 条件保证旧执行者迟到返回时更新 0 行。
 */
public interface ReportFileRepository extends JpaRepository<ReportFile, Long> {

    Optional<ReportFile> findByReportVersionIdAndFileType(Long reportVersionId, String fileType);

    default Optional<ReportFile> findByVersion(Long reportVersionId) {
        return findByReportVersionIdAndFileType(reportVersionId, ReportFile.PDF);
    }

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportFile f set f.state = 'RUNNING', f.executionToken = :token, f.leaseUntil = :until, "
            + "f.attempts = f.attempts + 1, f.updatedAt = :now, f.failReason = null, f.errorCode = null, "
            + "f.nextAttemptAt = null "
            + "where f.id = :id and (f.state in ('PENDING', 'RETRY_WAIT') "
            + "     or (f.state = 'RUNNING' and (f.leaseUntil is null or f.leaseUntil < :now))) "
            + "and (f.nextAttemptAt is null or f.nextAttemptAt <= :now)")
    @Transactional
    int claim(@Param("id") Long id, @Param("token") String token,
              @Param("until") LocalDateTime until, @Param("now") LocalDateTime now);

    /** 到期任务：待处理/退避到点，或租约过期的 RUNNING（进程崩溃后接手）。 */
    @Query("select f.id from ReportFile f where "
            + "(f.state in ('PENDING', 'RETRY_WAIT') and (f.nextAttemptAt is null or f.nextAttemptAt <= :now)) "
            + "or (f.state = 'RUNNING' and (f.leaseUntil is null or f.leaseUntil < :now)) "
            + "order by f.id")
    List<Long> findDueIds(@Param("now") LocalDateTime now, Pageable pageable);

    /** 渲染并上传后先记候选对象：状态提交失败时，下一次据此核验对象是否已存在。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportFile f set f.candidateObjectKey = :key, f.sha256 = :sha, f.sizeBytes = :size, "
            + "f.pageCount = :pages, f.templateVersion = :template, f.updatedAt = :now "
            + "where f.id = :id and f.executionToken = :token")
    @Transactional
    int recordCandidate(@Param("id") Long id, @Param("token") String token,
                        @Param("key") String key, @Param("sha") String sha, @Param("size") long size,
                        @Param("pages") int pages, @Param("template") String template,
                        @Param("now") LocalDateTime now);

    /**
     * 终态 READY：条件里同时带 token 与「未 READY」，旧执行者/重复提交都写不进来。
     * 调用方必须先在 OSS 侧 head 确认对象存在，这里才写 object_key。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportFile f set f.state = 'READY', f.objectKey = :key, f.sizeBytes = :size, "
            + "f.sha256 = :sha, f.pageCount = :pages, f.leaseUntil = null, f.executionToken = null, "
            + "f.failReason = null, f.errorCode = null, f.nextAttemptAt = null, f.updatedAt = :now "
            + "where f.id = :id and f.executionToken = :token and f.state = 'RUNNING'")
    @Transactional
    int markReady(@Param("id") Long id, @Param("token") String token, @Param("key") String key,
                  @Param("size") long size, @Param("sha") String sha, @Param("pages") int pages,
                  @Param("now") LocalDateTime now);

    /** 上传/对象核验失败：可重试，退避后再来；保留 candidate 以便下次只核验不重渲染。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportFile f set f.state = 'RETRY_WAIT', f.leaseUntil = null, f.executionToken = null, "
            + "f.failReason = :reason, f.errorCode = :code, f.nextAttemptAt = :next, f.updatedAt = :now "
            + "where f.id = :id and f.executionToken = :token")
    @Transactional
    int markRetryWait(@Param("id") Long id, @Param("token") String token, @Param("code") String code,
                      @Param("reason") String reason, @Param("next") LocalDateTime next,
                      @Param("now") LocalDateTime now);

    /** 渲染失败或版本不可发布：终态，等人工补偿。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportFile f set f.state = 'FAILED', f.leaseUntil = null, f.executionToken = null, "
            + "f.failReason = :reason, f.errorCode = :code, f.nextAttemptAt = null, f.updatedAt = :now "
            + "where f.id = :id and f.executionToken = :token")
    @Transactional
    int markFailed(@Param("id") Long id, @Param("token") String token, @Param("code") String code,
                   @Param("reason") String reason, @Param("now") LocalDateTime now);

    /** 人工补偿：FAILED / RETRY_WAIT 回到 PENDING，重试次数重新计算并留痕。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportFile f set f.state = 'PENDING', f.attempts = 0, f.nextAttemptAt = :now, "
            + "f.executionToken = null, f.leaseUntil = null, f.failReason = null, f.errorCode = null, "
            + "f.operator = :operator, f.reason = :reason, f.updatedAt = :now "
            + "where f.id = :id and f.state in ('FAILED', 'RETRY_WAIT')")
    @Transactional
    int requeue(@Param("id") Long id, @Param("operator") String operator, @Param("reason") String reason,
                @Param("now") LocalDateTime now);

    List<ReportFile> findByStateOrderByIdAsc(String state);
}
