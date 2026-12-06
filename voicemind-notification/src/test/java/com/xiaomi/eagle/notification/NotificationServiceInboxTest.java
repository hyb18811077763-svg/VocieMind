package com.xiaomi.eagle.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import com.xiaomi.eagle.contract.event.EventEnvelope;
import com.xiaomi.eagle.contract.event.ReportPublishedEvent;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "voicemind.notification.consumer-enabled=true",
        "voicemind.notification.allowed-users=alice,analyst",
        "voicemind.security.gateway-secret=test-notify-gw-secret"
})
@AutoConfigureMockMvc
class NotificationServiceInboxTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private NotificationInboxService inboxService;

    @Autowired
    private NotificationRabbitConsumer rabbitConsumer;

    @Autowired
    private InboxMessageRepository inboxRepository;

    @Autowired
    private InboxConsumeLogRepository consumeLogRepository;

    @MockitoBean
    private NotificationRecipientClient recipientClient;

    @MockitoBean
    private RabbitTemplate rabbitTemplate;

    @Test
    void scopedRecipientResolutionDoesNotBroadenDeliveryAndRollsBackOnFailure() {
        when(recipientClient.resolveRecipients(anyString()))
                .thenReturn(List.of())
                .thenThrow(new IllegalStateException("授权服务不可用"))
                .thenReturn(List.of("alice"));
        var scope = "ds:电商:demo|sku:P0099";
        var empty = new EventEnvelope<>("evt-empty-scope", "REPORT_PUBLISHED", 1, Instant.now(), "tr-empty",
                "89", 1L, new ReportPublishedEvent(89L, 8901L, "WEEKLY", "FULL", scope,
                Instant.now(), "2026-11-30", "范围内摘要"));
        var retry = new EventEnvelope<>("evt-retry-scope", "REPORT_PUBLISHED", 1, Instant.now(), "tr-retry",
                "89", 1L, empty.payload());

        inboxService.processPublishedEvent(empty);
        assertThat(inboxRepository.findAll()).noneMatch(row -> Long.valueOf(8901L).equals(row.getReportVersionId()));
        assertThat(consumeLogRepository.findByEventId(empty.eventId())).isPresent();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> inboxService.processPublishedEvent(retry))
                .isInstanceOf(IllegalStateException.class);
        assertThat(consumeLogRepository.findByEventId(retry.eventId())).isEmpty();
        inboxService.processPublishedEvent(retry);
        assertThat(inboxRepository.findByReportVersionIdAndReceiverUserId(8901L, "alice")).isPresent();
    }

    @Test
    void rabbitConsumerDeduplicatesPreservesHistoricalReadStateAndEnforcesAccess() throws Exception {
        // 1) 模拟已存在的历史已读消息（迁移前由旧服务写入）-> 独立 Notification 必须保留原数据与已读状态
        InboxMessageEntity legacyRead = new InboxMessageEntity();
        legacyRead.setEventId("evt-legacy-001");
        legacyRead.setReportId(10L);
        legacyRead.setReportVersionId(1001L);
        legacyRead.setReportType("WEEKLY");
        legacyRead.setMode("FULL");
        legacyRead.setReportScopeRef("ds:电商:demo|sku:P0001");
        legacyRead.setReceiverUserId("alice");
        legacyRead.setTitle("历史自动周报已发布");
        legacyRead.setSummary("历史摘要");
        legacyRead.setReadStatus(true);
        legacyRead.setReadAt(LocalDateTime.of(2026, 12, 1, 9, 0));
        legacyRead.setCreatedAt(LocalDateTime.of(2026, 12, 1, 8, 0));
        inboxRepository.saveAndFlush(legacyRead);

        // 2) 新报告发布事件经 RabbitMQ 消费者投递 2 次 -> 只生成 1 条新通知且手动 ACK
        when(recipientClient.resolveRecipients(anyString())).thenReturn(List.of("alice", "analyst"));
        EventEnvelope<ReportPublishedEvent> env = new EventEnvelope<>(
                "evt-notify-v21-001", "REPORT_PUBLISHED", 1, Instant.now(), "tr-1",
                "88", 1L,
                new ReportPublishedEvent(88L, 8801L, "WEEKLY", "FULL",
                        "ds:电商:demo|sku:P0001", Instant.now(), "2026-11-30", "周报完整版摘要"));
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(77L);
        Message amqpMsg = new Message(mapper.writeValueAsString(env).getBytes(StandardCharsets.UTF_8), props);
        Channel channel = Mockito.mock(Channel.class);

        rabbitConsumer.onMessage(amqpMsg, channel);
        rabbitConsumer.onMessage(amqpMsg, channel); // 重复投递幂等忽略
        verify(channel, times(2)).basicAck(77L, false);

        assertThat(consumeLogRepository.findByEventId("evt-notify-v21-001")).isPresent();
        // alice 共有 2 条（1 条历史已读 + 1 条新未读），未读数必须为 1
        mockMvc.perform(get("/api/notifications/inbox/unread-count").header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unreadCount").value(1));

        mockMvc.perform(get("/api/notifications/inbox").header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].reportVersionId").value(8801))
                .andExpect(jsonPath("$.data[0].read").value(false))
                .andExpect(jsonPath("$.data[1].reportVersionId").value(1001))
                .andExpect(jsonPath("$.data[1].read").value(true));

        // 3) 标记新消息已读后未读数归零，历史消息 readAt 不受破坏
        Long newMsgId = inboxRepository.findByReportVersionIdAndReceiverUserId(8801L, "alice")
                .orElseThrow().getId();
        mockMvc.perform(post("/api/notifications/inbox/{id}/read", newMsgId).header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updated").value(1));
        mockMvc.perform(get("/api/notifications/inbox/unread-count").header("X-User", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unreadCount").value(0));

        // 4) 未在白名单用户拒绝访问 (403)；可信网关签名校验拒绝伪造身份
        mockMvc.perform(get("/api/notifications/inbox").header("X-User", "intruder"))
                .andExpect(status().isForbidden());

        NotificationAccessGuard strictGuard = new NotificationAccessGuard(
                true, true, false, "test-notify-gw-secret", "", "");
        org.springframework.http.HttpHeaders okHeaders = new org.springframework.http.HttpHeaders();
        String sig = HmacServiceSigner.signGatewayUser("test-notify-gw-secret", "alice", System.currentTimeMillis(), "tr-gw");
        okHeaders.add(ServiceAuthHeaders.HEADER_GATEWAY_USER, "alice");
        okHeaders.add(ServiceAuthHeaders.HEADER_GATEWAY_VERIFIED, sig);
        okHeaders.add(ServiceAuthHeaders.HEADER_TRACE_ID, "tr-gw");
        assertThat(strictGuard.requireUser(okHeaders, "查看站内信")).isEqualTo("alice");
    }
}
