package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.common.BusinessException;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 投影通知消费者（RocketMQ 推模式）。
 *
 * <p>照抄 {@code CollectResultConsumer} 的成熟做法：SmartLifecycle(phase=100)、
 * 定时重连、consumeMessageBatchMaxSize=1。业务判定全部在
 * {@link OfficialProjectionMessageHandler}，这里只做"ACK 还是重投"。
 *
 * <p>{@code consumers-enabled} 默认 false：通道默认关闭时不让任何人偷写 ES。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialProjectionConsumer implements SmartLifecycle {

    private final OfficialProjectionProperties properties;
    private final OfficialProjectionMessageHandler handler;

    @Value("${eagle.mq.official.transport:rocketmq}")
    private String transportMode = "rocketmq";

    private DefaultMQPushConsumer consumer;
    private volatile boolean running;

    @Override
    public void start() {
        if ("rabbitmq".equalsIgnoreCase(transportMode)) {
            log.info("official 投影消费者已切换至 RabbitMQ，跳过 RocketMQ 拉取");
            return;
        }
        if (!properties.isConsumersEnabled()) {
            log.info("official 投影消费者未启用（eagle.nlp.official.projection.consumers-enabled=false）");
            return;
        }
        startConsumer();
    }

    /** Broker 恢复后自动重连。 */
    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    public void ensureStarted() {
        if (properties.isConsumersEnabled() && !running) {
            startConsumer();
        }
    }

    private synchronized void startConsumer() {
        if (running) {
            return;
        }
        try {
            DefaultMQPushConsumer c = new DefaultMQPushConsumer(properties.getConsumerGroup());
            c.setNamesrvAddr(properties.getNameServer());
            c.setConsumeThreadMin(1);
            c.setConsumeThreadMax(Math.max(1, properties.getConsumeThreads()));
            c.setConsumeMessageBatchMaxSize(1);
            c.subscribe(properties.getTopic(), "*");
            c.registerMessageListener((MessageListenerConcurrently) (msgs, context) -> onMessages(msgs));
            c.start();
            this.consumer = c;
            this.running = true;
            log.info("official 投影消费者已启动 topic={} group={}", properties.getTopic(),
                    properties.getConsumerGroup());
        } catch (Exception e) {
            log.warn("official 投影消费者启动失败，稍后重试: {}", e.getMessage());
        }
    }

    private ConsumeConcurrentlyStatus onMessages(List<MessageExt> msgs) {
        for (MessageExt m : msgs) {
            String body = new String(m.getBody(), StandardCharsets.UTF_8);
            try {
                OfficialProjectionMessageHandler.Result result = handler.handleBodies(List.of(body));
                if (result.ack()) {
                    continue;
                }
                if (m.getReconsumeTimes() >= properties.getMaxReconsumeTimes()) {
                    // 不让消息进 broker DLQ 后无人管：义务已经记在 Mongo（PENDING/FAILED），
                    // 终态可查、可对账重登，这里直接 ACK 收敛。
                    log.error("official 通知重投 {} 次仍未落定，收敛为 ACK（Mongo 内保留义务）msgId={}",
                            m.getReconsumeTimes(), m.getMsgId());
                    continue;
                }
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            } catch (BusinessException contract) {
                log.error("official 通知处理契约异常，跳过 msgId={}: {}", m.getMsgId(), contract.getMessage());
            } catch (Exception e) {
                log.error("official 通知处理异常，稍后重投 msgId={}", m.getMsgId(), e);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        }
        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }

    @Override
    public void stop() {
        if (consumer != null) {
            consumer.shutdown();
            running = false;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 100;
    }

    @PreDestroy
    public void shutdown() {
        stop();
    }
}
