package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.ReviewImportRow;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ReviewImportRowRepository extends JpaRepository<ReviewImportRow, Long> {

    List<ReviewImportRow> findByBatchIdOrderByRowNoAsc(Long batchId);

    List<ReviewImportRow> findByBatchIdAndStatusOrderByRowNoAsc(Long batchId, String status);

    long countByBatchIdAndStatus(Long batchId, String status);
}
