package com.xiaomi.eagle.official.reconcile;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OfficialReconcileRecordRepository extends JpaRepository<OfficialReconcileRecord, Long> {

    List<OfficialReconcileRecord> findByDatasetKeyOrderByIdDesc(String datasetKey, Pageable pageable);

    List<OfficialReconcileRecord> findAllByOrderByIdDesc(Pageable pageable);
}
