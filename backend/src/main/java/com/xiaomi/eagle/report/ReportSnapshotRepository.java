package com.xiaomi.eagle.report;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ReportSnapshotRepository extends JpaRepository<ReportSnapshot, Long> {

    Optional<ReportSnapshot> findBySnapshotId(String snapshotId);

    Optional<ReportSnapshot> findByRunId(String runId);

    Optional<ReportSnapshot> findFirstByJobIdOrderByIdDesc(Long jobId);
}
