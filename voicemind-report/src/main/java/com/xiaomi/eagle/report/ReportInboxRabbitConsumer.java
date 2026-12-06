package com.xiaomi.eagle.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.contract.event.EventEnvelope;
import com.xiaomi.eagle.contract.event.ReportPublishedEvent;
import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.contract.mq.ReliableRabbitPublisher;
import com.xiaomi.eagle.contract.mq.SteppedRetryHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 报告发布站内信 RabbitMQ 消费者：手动 ACK，消费落库成功后确认；
 * 契约错误直接进 DLQ，瞬态异常走 10s/1m/5m 阶梯延迟队列。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.report.inbox-consumer", name = "enabled", havingValue = "true")
public class ReportInboxRabbitConsumer {

    private final ReportInboxService inboxService;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = RabbitMqTopology.Q_REPORT_INBOX, ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String raw = new String(message.getBody(), StandardCharsets.UTF_8);
        SteppedRetryHandler retryHandler = new SteppedRetryHandler(new ReliableRabbitPublisher(rabbitTemplate));

        EventEnvelope<ReportPublishedEvent> envelope;
        try {
            envelope = objectMapper.readValue(raw, new TypeReference<>() {
            });
            if (envelope == null || envelope.eventId() == null || envelope.payload() == null) {
                throw new IllegalArgumentException("Missing eventId or payload");
            }
        } catch (Exception badContract) {
            retryHandler.sendToDlqAndAck(message, channel, RabbitMqTopology.RK_REPORT_PUBLISHED,
                    "CONTRACT_INVALID:" + badContract.getMessage());
            return;
        }

        try {
            boolean created = inboxService.processPublishedEvent(envelope, null);
            channel.basicAck(tag, false);
            log.info("report inbox consumed eventId={} created={}", envelope.eventId(), created);
        } catch (Exception transientErr) {
            retryHandler.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_REPORT_PUBLISHED,
                    3, transientErr.getMessage());
        }
    }
}
