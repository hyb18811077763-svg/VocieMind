package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.search.sync.ReviewIndexCoverage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ReviewIndexCoverageRepository extends JpaRepository<ReviewIndexCoverage, Long> {

    Optional<ReviewIndexCoverage> findByDatasetKeyAndBizDate(String datasetKey, LocalDate bizDate);

    List<ReviewIndexCoverage> findByDatasetKeyAndBizDateBetweenOrderByBizDateAsc(String datasetKey,
                                                                                LocalDate start, LocalDate end);

    List<ReviewIndexCoverage> findTop100ByOrderByCheckedAtDesc();
}
