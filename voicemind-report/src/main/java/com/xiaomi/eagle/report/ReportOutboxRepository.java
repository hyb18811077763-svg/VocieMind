package com.xiaomi.eagle.report;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ReportOutboxRepository extends JpaRepository<ReportOutbox, Long> {

    Optional<ReportOutbox> findByEventId(String eventId);

    @Query("select o from ReportOutbox o where o.status = 'PENDING' "
            + "and (o.nextAttemptAt is null or o.nextAttemptAt <= :now) order by o.id asc")
    List<ReportOutbox> findDue(@Param("now") LocalDateTime now, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportOutbox o set o.status = 'SENDING', o.updatedAt = :now "
            + "where o.id = :id and o.status = 'PENDING'")
    @Transactional
    int claim(@Param("id") Long id, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update ReportOutbox o set o.status = 'PENDING', o.updatedAt = :now "
            + "where o.status = 'SENDING' and o.updatedAt < :staleBefore")
    @Transactional
    int reclaimStale(@Param("staleBefore") LocalDateTime staleBefore, @Param("now") LocalDateTime now);
}
