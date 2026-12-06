package com.xiaomi.eagle.sparkexec;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface SparkGovJobRunRepository extends JpaRepository<SparkGovJobRunEntity, Long> {

    Optional<SparkGovJobRunEntity> findFirstByStatusAndLeaseUntilAfterOrderByIdDesc(
            String status, LocalDateTime now);

    Optional<SparkGovJobRunEntity> findFirstByStatusOrderByIdDesc(String status);

    Optional<SparkGovJobRunEntity> findFirstByOrderByIdDesc();

    List<SparkGovJobRunEntity> findTop20ByOrderByIdDesc();
}
