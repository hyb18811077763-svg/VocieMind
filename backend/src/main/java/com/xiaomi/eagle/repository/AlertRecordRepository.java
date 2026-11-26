package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AlertRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Optional;

@Repository
public interface AlertRecordRepository extends JpaRepository<AlertRecord, Long> {

    Optional<AlertRecord> findByRuleIdAndDimensionAndTargetNameAndWindowStartAndWindowEnd(
            Long ruleId, String dimension, String targetName, LocalDate windowStart, LocalDate windowEnd);

    long countByStatus(String status);

    Page<AlertRecord> findByStatusIgnoreCase(String status, Pageable pageable);
}
