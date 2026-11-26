package com.xiaomi.eagle.report;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ReportSnapshotDocRepository extends JpaRepository<ReportSnapshotDoc, Long> {

    Optional<ReportSnapshotDoc> findByDocId(String docId);
}
