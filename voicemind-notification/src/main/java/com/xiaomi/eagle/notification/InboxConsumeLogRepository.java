package com.xiaomi.eagle.notification;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface InboxConsumeLogRepository extends JpaRepository<InboxConsumeLogEntity, Long> {

    Optional<InboxConsumeLogEntity> findByEventId(String eventId);
}
