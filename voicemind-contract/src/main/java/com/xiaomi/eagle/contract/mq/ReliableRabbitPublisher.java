package com.xiaomi.eagle.contract.mq;

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * RabbitMQ 可靠投递器：分离 {@code eventId}（跨进程幂等键）与 {@code attemptId}（单次 Confirm 对账键），
 * 强制等待 Broker Confirm ACK 且无 ReturnCallback 退回才算发布成功。
 */
@Slf4j
public class ReliableRabbitPublisher {

    private static final long DEFAULT_CONFIRM_TIMEOUT_MS = 5_000L;

    private final RabbitTemplate rabbitTemplate;
    private final long confirmTimeoutMs;

    public ReliableRabbitPublisher(RabbitTemplate rabbitTemplate) {
        this(rabbitTemplate, DEFAULT_CONFIRM_TIMEOUT_MS);
    }

    public ReliableRabbitPublisher(RabbitTemplate rabbitTemplate, long confirmTimeoutMs) {
        this.rabbitTemplate = rabbitTemplate;
        this.confirmTimeoutMs = Math.max(1_000L, confirmTimeoutMs);
        this.rabbitTemplate.setMandatory(true);
    }

    public PublishReceipt publish(String exchange, String routingKey, String eventId,
                                  String traceId, String jsonBody) throws Exception {
        return publish(exchange, routingKey, eventId, traceId, jsonBody, Map.of());
    }

    public PublishReceipt publish(String exchange, String routingKey, String eventId,
                                  String traceId, String jsonBody,
                                  Map<String, Object> extraHeaders) throws Exception {
        String attemptId = UUID.randomUUID().toString();
        CorrelationData correlationData = new CorrelationData(attemptId);

        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding(StandardCharsets.UTF_8.name());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(eventId);
        props.setCorrelationId(attemptId);
        props.setHeader(RabbitMqTopology.HEADER_EVENT_ID, eventId);
        props.setHeader(RabbitMqTopology.HEADER_ATTEMPT_ID, attemptId);
        if (traceId != null && !traceId.isBlank()) {
            props.setHeader(RabbitMqTopology.HEADER_TRACE_ID, traceId);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(props::setHeader);
        }

        Message message = new Message(jsonBody.getBytes(StandardCharsets.UTF_8), props);
        rabbitTemplate.send(exchange, routingKey, message, correlationData);

        CorrelationData.Confirm confirm = correlationData.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
        if (confirm == null || !confirm.isAck()) {
            String reason = confirm == null ? "null-confirm" : confirm.getReason();
            throw new IllegalStateException("RabbitMQ publish NACK exchange=" + exchange
                    + " rk=" + routingKey + " attemptId=" + attemptId + " reason=" + reason);
        }
        if (correlationData.getReturned() != null) {
            throw new IllegalStateException("RabbitMQ message returned (unroutable) exchange=" + exchange
                    + " rk=" + routingKey + " replyText=" + correlationData.getReturned().getReplyText());
        }
        return new PublishReceipt(eventId, attemptId);
    }

    public record PublishReceipt(String eventId, String attemptId) {
    }
}
