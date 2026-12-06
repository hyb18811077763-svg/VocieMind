package com.xiaomi.eagle.ai.v2.harness;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AnalysisSnapshotRepository extends JpaRepository<AnalysisSnapshotEntity, String> {

    Optional<AnalysisSnapshotEntity> findFirstBySessionIdOrderByCreatedAtDesc(String sessionId);

    Optional<AnalysisSnapshotEntity> findFirstByOwnerHashAndSessionIdOrderByCreatedAtDesc(
            String ownerHash, String sessionId);
}
