package com.xiaomi.eagle.analytics;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface DataSnapshotRepository extends JpaRepository<DataSnapshotEntity, String> {

    List<DataSnapshotEntity> findByExpiresAtBefore(LocalDateTime cutoff);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from DataSnapshotEntity s where s.snapshotId = :id")
    Optional<DataSnapshotEntity> findByIdForUpdate(@Param("id") String id);
}
