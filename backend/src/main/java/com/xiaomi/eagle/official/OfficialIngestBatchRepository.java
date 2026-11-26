package com.xiaomi.eagle.official;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface OfficialIngestBatchRepository extends JpaRepository<OfficialIngestBatch, Long> {

    Optional<OfficialIngestBatch> findByIngestBatchId(String ingestBatchId);

    boolean existsByIngestBatchId(String ingestBatchId);

    /**
     * 范围就绪检查用：某数据集下所有非目标状态的批次（按 id 升序，最早的在最前）。
     *
     * <p>只新增派生查询，不动既有读写语义；未完成批次正常应为极少数，
     * 所以不额外建索引，靠 {@code idx_official_ingest_ds} 的 dataset_key 前缀过滤即可。
     */
    List<OfficialIngestBatch> findByDatasetKeyAndStateNotOrderByIdAsc(String datasetKey, String state);
}
