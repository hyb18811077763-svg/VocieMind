package com.xiaomi.eagle.official;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OfficialIngestItemRepository extends JpaRepository<OfficialIngestItem, Long> {

    boolean existsByIngestBatchIdAndEventId(String ingestBatchId, String eventId);

    List<OfficialIngestItem> findByIngestBatchIdOrderByIndexNoAsc(String ingestBatchId);

    long countByIngestBatchId(String ingestBatchId);

    long countByIngestBatchIdAndOutcome(String ingestBatchId, String outcome);
}
