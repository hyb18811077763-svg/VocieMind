package com.xiaomi.eagle.notification;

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
 * 独立 Notification 服务的 RabbitMQ 站内信消费者：
 * <ul>
 *   <li>手动 ACK：只有本地事务完成消费日志与站内信落库后才确认消息；</li>
 *   <li>契约损坏直接隔离至死信队列（DLQ），瞬态异常进入 10s / 1m / 5m 阶梯重试队列。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "voicemind.notification", name = "consumer-enabled", havingValue = "true")
public class NotificationRabbitConsumer {

    private final NotificationInboxService inboxService;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = RabbitMqTopology.Q_REPORT_INBOX, ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String raw = new String(message.getBody(), StandardCharsets.UTF_8);
        SteppedRetryHandler retryHandler = new SteppedRetryHandler(new ReliableRabbitPublisher(rabbitTemplate));

        // ① 校验事件信封与报告发布载荷格式，非法报文不死循环重试，直接进 DLQ 留痕。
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

        // ② 事务落库站内信与幂等消费记录成功后手动 ACK；数据库抖动等瞬态错误进入阶梯重试。
        try {
            boolean created = inboxService.processPublishedEvent(envelope);
            channel.basicAck(tag, false);
            log.info("notification inbox consumed eventId={} versionId={} created={}",
                    envelope.eventId(), envelope.payload().reportVersionId(), created);
        } catch (Exception transientErr) {
            retryHandler.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_REPORT_PUBLISHED,
                    3, transientErr.getMessage());
        }
    }
}
