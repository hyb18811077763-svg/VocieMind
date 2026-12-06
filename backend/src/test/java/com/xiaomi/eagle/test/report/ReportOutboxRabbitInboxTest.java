package com.xiaomi.eagle.test.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import com.xiaomi.eagle.report.InboxConsumeLogRepository;
import com.xiaomi.eagle.report.InboxMessageRepository;
import com.xiaomi.eagle.report.ReportInboxService;
import com.xiaomi.eagle.report.ReportJob;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportOnDemandService;
import com.xiaomi.eagle.report.ReportOutbox;
import com.xiaomi.eagle.report.ReportOutboxRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:report_outbox_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.beauty-demo.enabled=false",
        "eagle.report.access.require-auth=true",
        "eagle.report.access.users=alice,bob",
        "eagle.report.access.grants=alice=ds:美妆:demo|sku:SKU-1;bob=ds:美妆:demo|sku:SKU-2"
})
@ActiveProfiles("test")
class ReportOutboxRabbitInboxTest {

    @Autowired
    private ReportOnDemandService onDemandService;
    @Autowired
    private ReportOutboxRepository outboxRepository;
    @Autowired
    private ReportInboxService inboxService;
    @Autowired
    private InboxMessageRepository inboxRepository;
    @Autowired
    private InboxConsumeLogRepository consumeLogRepository;
    @Autowired
    private ReportJobRepository jobRepository;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void onDemandWritesOutboxTransactionallyAndInboxDeduplicatesAcrossReplays() throws Exception {
        ReportContractDtos.OnDemandReportRequest req = new ReportContractDtos.OnDemandReportRequest(
                "idem-test-001", "sess-1", "req-1", "alice",
                "DAILY", LocalDate.of(2026, 11, 24), "ds:美妆:demo|sku:SKU-1",
                "ds:美妆:demo", "SKU-1", null, null,
                "SKU-1 按需日报", "共10条", "整体平稳",
                Map.of("T", 10, "N", 2), List.of(), List.of("包装漏液"), List.of(), List.of("改进包材"), List.of("G4_OK"));

        ReportContractDtos.OnDemandReportResponse res1 = onDemandService.save(req);
        assertTrue(res1.created());
        assertNotNull(res1.versionId());

        // 同幂等键同内容重复调用 -> 幂等返回原版本
        ReportContractDtos.OnDemandReportResponse res2 = onDemandService.save(req);
        assertFalse(res2.created());
        assertEquals(res1.versionId(), res2.versionId());

        // 同幂等键不同内容 -> 409 冲突
        ReportContractDtos.OnDemandReportRequest conflictReq = new ReportContractDtos.OnDemandReportRequest(
                "idem-test-001", "sess-1", "req-1", "alice",
                "DAILY", LocalDate.of(2026, 11, 24), "ds:美妆:demo|sku:SKU-1",
                "ds:美妆:demo", "SKU-1", null, null,
                "被篡改标题", "共99条", "内容不同",
                Map.of("T", 99), List.of(), List.of(), List.of(), List.of(), List.of());
        assertThrows(com.xiaomi.eagle.common.BusinessException.class, () -> onDemandService.save(conflictReq));

        String eventId = "REPORT_PUBLISHED:" + res1.versionId();
        ReportOutbox outbox = outboxRepository.findByEventId(eventId).orElseThrow();
        assertEquals("PENDING", outbox.getStatus());

        var envelope = objectMapper.readValue(outbox.getPayload(),
                new com.fasterxml.jackson.core.type.TypeReference<com.xiaomi.eagle.contract.event.EventEnvelope<com.xiaomi.eagle.contract.event.ReportPublishedEvent>>() {
                });

        // 首次消费：只有有权限的 alice 收到站内信，bob 不越权接收
        assertTrue(inboxService.processPublishedEvent(envelope, null));
        assertTrue(consumeLogRepository.findByEventId(eventId).isPresent());
        assertEquals(1, inboxRepository.countByReceiverUserIdAndReadStatusFalse("alice"));
        assertEquals(0, inboxRepository.countByReceiverUserIdAndReadStatusFalse("bob"));

        // 重复投递同一事件 -> 幂等忽略，0 重复站内信
        assertFalse(inboxService.processPublishedEvent(envelope, null));
        assertEquals(1, inboxRepository.countByReceiverUserIdAndReadStatusFalse("alice"));
    }

    @Test
    void reportJobHeartbeatRenewsLeaseOnlyForCurrentOwner() {
        ReportJob job = new ReportJob();
        job.setReportType("WEEKLY");
        job.setBizDate(LocalDate.of(2026, 11, 24));
        job.setScopeKey("ds:美妆:demo|hb");
        job.setPeriodKey("WEEKLY:2026-W48");
        job.setStatus("RUNNING");
        job.setStage("ANALYZING");
        job.setLeaseOwner("worker-1");
        job.setLeaseUntil(LocalDateTime.now().plusSeconds(60));
        job = jobRepository.save(job);

        int ok = jobRepository.renewLease(job.getId(), "worker-1",
                LocalDateTime.now().plusSeconds(180), LocalDateTime.now());
        assertEquals(1, ok);

        int stale = jobRepository.renewLease(job.getId(), "worker-other",
                LocalDateTime.now().plusSeconds(180), LocalDateTime.now());
        assertEquals(0, stale);
    }
}
