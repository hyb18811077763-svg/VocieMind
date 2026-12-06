package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.event.EventEnvelope;
import com.xiaomi.eagle.contract.event.ReportPublishedEvent;
import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 报告发布事务性 Outbox 登记服务：在 {@link ReportVersionLedger#commit} 同一本地事务内原子写库。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportOutboxService {

    private final ReportOutboxRepository repository;
    private final ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.REQUIRED)
    public void enqueuePublished(ReportRecord record, ReportVersion version, String headline, String traceId) {
        if (record == null || version == null) {
            return;
        }
        String eventId = "REPORT_PUBLISHED:" + version.getId();
        if (repository.findByEventId(eventId).isPresent()) {
            return;
        }
        ReportPublishedEvent payload = new ReportPublishedEvent(
                record.getId(),
                version.getId(),
                record.getReportType(),
                version.getMode(),
                record.getScopeKey(),
                Instant.now(),
                record.getBizDate() == null ? null : record.getBizDate().toString(),
                headline
        );
        EventEnvelope<ReportPublishedEvent> envelope = new EventEnvelope<>(
                eventId,
                "REPORT_PUBLISHED",
                1,
                Instant.now(),
                traceId == null || traceId.isBlank() ? UUID.randomUUID().toString() : traceId,
                String.valueOf(record.getId()),
                version.getVersionNo(),
                payload
        );
        ReportOutbox row = new ReportOutbox();
        row.setEventId(eventId);
        row.setEventType("REPORT_PUBLISHED");
        row.setExchangeName(RabbitMqTopology.EXCHANGE_REPORT);
        row.setRoutingKey(RabbitMqTopology.RK_REPORT_PUBLISHED);
        row.setAggregateId(String.valueOf(record.getId()));
        row.setAggregateVersion(version.getVersionNo());
        row.setPayload(serialize(envelope));
        row.setStatus("PENDING");
        row.setAttempts(0);
        row.setNextAttemptAt(LocalDateTime.now());
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        try {
            repository.saveAndFlush(row);
        } catch (DataIntegrityViolationException dup) {
            log.info("report outbox already exists eventId={}", eventId);
        }
    }

    private String serialize(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("Outbox 序列化失败", e);
        }
    }
}
