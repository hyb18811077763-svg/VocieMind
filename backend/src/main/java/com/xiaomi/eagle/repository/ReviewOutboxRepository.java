package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.search.sync.ReviewOutbox;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 评论索引 Outbox。 */
public interface ReviewOutboxRepository extends JpaRepository<ReviewOutbox, Long> {

    @Query("select o from ReviewOutbox o where o.status in ('PENDING','FAILED')"
            + " and (o.nextAttemptAt is null or o.nextAttemptAt <= :now) order by o.id asc")
    List<ReviewOutbox> findDispatchable(@Param("now") LocalDateTime now, Pageable pageable);

    long countByStatus(String status);

    long countByDatasetKeyAndBizDateAndStatus(String datasetKey, LocalDate bizDate, String status);

    @Query("select count(o) from ReviewOutbox o where o.bizDate = :bizDate"
            + " and o.status in ('PENDING','FAILED')")
    long countOpenByBizDate(@Param("bizDate") LocalDate bizDate);

    long countByStatusAndAttemptsGreaterThanEqual(String status, int attempts);

    List<ReviewOutbox> findTop200ByStatusOrderByIdAsc(String status);
}
