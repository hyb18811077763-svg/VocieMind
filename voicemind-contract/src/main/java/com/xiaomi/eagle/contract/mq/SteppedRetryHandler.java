package com.xiaomi.eagle.contract.mq;

import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一手动 ACK 与阶梯延迟重试/死信隔离处理器。
 *
 * <p>严格禁止 {@code basicNack(tag, false, true)} 零延迟死循环；
 * 仅当重试/DLQ 投递经 Publisher Confirm 确认成功后，才 ACK 原消息。
 */
@Slf4j
public class SteppedRetryHandler {

    private final ReliableRabbitPublisher publisher;

    public SteppedRetryHandler(ReliableRabbitPublisher publisher) {
        this.publisher = publisher;
    }

    public int retryCount(Message message) {
        if (message == null || message.getMessageProperties() == null) {
            return 0;
        }
        Object raw = message.getMessageProperties().getHeader(RabbitMqTopology.HEADER_RETRY_COUNT);
        if (raw instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        if (raw != null) {
            try {
                return Math.max(0, Integer.parseInt(String.valueOf(raw).trim()));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 可恢复异常走阶梯延迟重试；超出最大次数后进 DLQ。
     * 若重试投递本身失败（如 Broker 短暂抖动），执行 {@code basicNack(requeue=false)} 或让异常触发重连，绝不提前 ACK。
     */
    public void handleRetryOrDlq(Message message, Channel channel,
                                 String mainRoutingKey, int maxRetries,
                                 String reason) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        int current = retryCount(message);
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        String eventId = headerOr(message.getMessageProperties(), RabbitMqTopology.HEADER_EVENT_ID,
                message.getMessageProperties().getMessageId());
        String traceId = headerOr(message.getMessageProperties(), RabbitMqTopology.HEADER_TRACE_ID, "");

        if (current < maxRetries) {
            int tier = Math.min(current, RabbitMqTopology.RETRY_DELAYS_MS.length - 1);
            String retryRk = RabbitMqTopology.retryRoutingKey(mainRoutingKey, tier);
            Map<String, Object> headers = new LinkedHashMap<>();
            headers.put(RabbitMqTopology.HEADER_RETRY_COUNT, current + 1);
            headers.put(RabbitMqTopology.HEADER_ERROR_REASON, clip(reason, 300));
            publisher.publish(RabbitMqTopology.EXCHANGE_RETRY, retryRk, eventId, traceId, body, headers);
            channel.basicAck(tag, false);
            log.warn("MQ 消息进入阶梯重试 tier={} count={} rk={} eventId={}",
                    RabbitMqTopology.RETRY_SUFFIXES[tier], current + 1, retryRk, eventId);
        } else {
            sendToDlqAndAck(message, channel, mainRoutingKey, reason);
        }
    }

    /** 不可恢复错误（契约非法 / 超过最大重试）：发往 DLQ 并确认原消息。 */
    public void sendToDlqAndAck(Message message, Channel channel,
                                String mainRoutingKey, String reason) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        String eventId = headerOr(message.getMessageProperties(), RabbitMqTopology.HEADER_EVENT_ID,
                message.getMessageProperties().getMessageId());
        String traceId = headerOr(message.getMessageProperties(), RabbitMqTopology.HEADER_TRACE_ID, "");

        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put(RabbitMqTopology.HEADER_RETRY_COUNT, retryCount(message));
        headers.put(RabbitMqTopology.HEADER_ERROR_REASON, clip(reason, 500));

        publisher.publish(RabbitMqTopology.EXCHANGE_DLX,
                RabbitMqTopology.dlqRoutingKey(mainRoutingKey), eventId, traceId, body, headers);
        channel.basicAck(tag, false);
        log.error("MQ 消息隔离至死信队列 rk={} eventId={} reason={}",
                RabbitMqTopology.dlqRoutingKey(mainRoutingKey), eventId, clip(reason, 200));
    }

    private static String headerOr(MessageProperties props, String key, String fallback) {
        if (props == null) {
            return fallback == null ? "" : fallback;
        }
        Object v = props.getHeader(key);
        if (v != null && !String.valueOf(v).isBlank()) {
            return String.valueOf(v);
        }
        return fallback == null ? "" : fallback;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
