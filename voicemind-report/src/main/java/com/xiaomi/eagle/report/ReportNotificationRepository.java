package com.xiaomi.eagle.report;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ReportNotificationRepository extends JpaRepository<ReportNotification, Long> {

    Optional<ReportNotification> findByEventKey(String eventKey);

    List<ReportNotification> findByStatusAndNextAttemptAtBeforeOrderByIdAsc(String status, LocalDateTime now,
                                                                            Pageable pageable);
}
