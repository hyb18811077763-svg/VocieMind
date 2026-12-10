package com.xiaomi.eagle.analytics;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface SnapshotLeaseRepository extends JpaRepository<SnapshotLeaseEntity, Long> {

    Optional<SnapshotLeaseEntity> findBySnapshotIdAndReportVersionId(String snapshotId, String reportVersionId);

    List<SnapshotLeaseEntity> findBySnapshotIdAndStatus(String snapshotId, String status);

    long countBySnapshotIdAndStatus(String snapshotId, String status);

    long countBySnapshotIdAndStatusAndLeaseUntilAfter(String snapshotId, String status, LocalDateTime now);
}
