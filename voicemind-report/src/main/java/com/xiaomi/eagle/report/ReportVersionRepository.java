package com.xiaomi.eagle.report;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ReportVersionRepository extends JpaRepository<ReportVersion, Long> {

    List<ReportVersion> findByRecordIdOrderByVersionNoDesc(Long recordId);

    /** 只列已发布版本：PREPARING（暂存未提交）对页面不可见。 */
    List<ReportVersion> findByRecordIdAndStatusOrderByVersionNoDesc(Long recordId, String status);

    Optional<ReportVersion> findFirstByRecordIdOrderByVersionNoDesc(Long recordId);

    Optional<ReportVersion> findFirstByRecordIdAndStatusOrderByVersionNoDesc(Long recordId, String status);

    Optional<ReportVersion> findByRunId(String runId);

    Optional<ReportVersion> findFirstByRunIdOrderByVersionNoDesc(String runId);

    /** 断点恢复：同一执行是否还有未提交的暂存版本。 */
    Optional<ReportVersion> findFirstByRunIdAndStatusOrderByVersionNoDesc(String runId, String status);

    long countByRecordIdAndStatus(Long recordId, String status);

    @Query("select coalesce(max(v.versionNo), 0) from ReportVersion v where v.recordId = :recordId")
    int maxVersionNo(@Param("recordId") Long recordId);
}
