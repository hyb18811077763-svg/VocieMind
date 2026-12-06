package com.xiaomi.eagle.report;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ReportRunRepository extends JpaRepository<ReportRun, Long> {

    Optional<ReportRun> findByRunId(String runId);

    List<ReportRun> findByJobIdOrderByAttemptDesc(Long jobId);

    long countByJobId(Long jobId);

    /** 接管：找这个任务还没结束的执行，沿用它的快照与冻结配置。 */
    Optional<ReportRun> findFirstByJobIdAndStatusOrderByIdDesc(Long jobId, String status);
}
