package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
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
 * 老板侧结果消费者。
 *
 * <p>只有「Hive 归档完成 + MySQL 任务状态写成功」才确认消息；
 * 归档失败返回重投，重投耗尽由 {@link CollectResultService} 收敛为最终失败。
 * Broker 未启动时应用照常启动，消费者按固定间隔重连。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectResultConsumer implements SmartLifecycle {

    private final CollectMessageCodec codec;
    private final CollectResultService resultService;
    private final CollectV3Properties properties;

    @Value("${eagle.mq.collect.transport:rabbitmq}")
    private String transportMode = "rabbitmq";

    private DefaultMQPushConsumer consumer;
    private volatile boolean running;

    @Override
    public void start() {
        if ("rabbitmq".equalsIgnoreCase(transportMode)) {
            log.info("采集结果消费者已切换至 RabbitMQ，跳过 RocketMQ 拉取");
            return;
        }
        if (!properties.getRocketmq().isConsumersEnabled()) {
            log.info("结果消费者未启用（consumers-enabled=false）");
            return;
        }
        startConsumer();
    }

    /** Broker 恢复后自动重连。 */
    @Scheduled(fixedDelay = 15_000, initialDelay = 15_000)
    public void ensureStarted() {
        if (properties.isEnabled() && properties.getRocketmq().isConsumersEnabled() && !running) {
            startConsumer();
        }
    }

    private synchronized void startConsumer() {
        if (running) {
            return;
        }
        try {
            DefaultMQPushConsumer c = new DefaultMQPushConsumer(CollectContracts.CONSUMER_GROUP_BOSS);
            c.setNamesrvAddr(properties.getRocketmq().getNameServer());
            c.setConsumeThreadMin(1);
            c.setConsumeThreadMax(2);
            c.setConsumeMessageBatchMaxSize(1);
            c.subscribe(CollectContracts.TOPIC_RESULT, "*");
            c.registerMessageListener((MessageListenerConcurrently) (msgs, context) -> onMessages(msgs));
            c.start();
            this.consumer = c;
            this.running = true;
            log.info("老板结果消费者已启动: topic={} group={}", CollectContracts.TOPIC_RESULT,
                    CollectContracts.CONSUMER_GROUP_BOSS);
        } catch (Exception e) {
            log.warn("结果消费者启动失败，稍后重试: {}", e.getMessage());
        }
    }

    private ConsumeConcurrentlyStatus onMessages(List<MessageExt> msgs) {
        for (MessageExt m : msgs) {
            String body = new String(m.getBody(), StandardCharsets.UTF_8);
            try {
                CollectResultMessage message = codec.decodeResult(body);
                log.info("收到结果消息: taskId={} status={} resultKey={} chunk={}/{} reconsume={}",
                        message.taskId(), message.status(), message.resultKey(), message.chunkIndex(),
                        message.chunkTotal(), m.getReconsumeTimes());
                CollectResultService.Outcome outcome = resultService.handle(message, m.getReconsumeTimes());
                if (outcome == CollectResultService.Outcome.RECONSUME) {
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            } catch (com.xiaomi.eagle.common.BusinessException contract) {
                // 契约不合法：重投也不会变好，记录后跳过
                log.error("结果消息不符合契约，跳过: msgId={} reason={}", m.getMsgId(), contract.getMessage());
            } catch (Exception e) {
                log.error("结果处理异常，稍后重投: msgId={}", m.getMsgId(), e);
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
        // 比 Web 容器晚启动，避免消费到尚未就绪的依赖
        return 100;
    }

    @PreDestroy
    public void shutdown() {
        stop();
    }
}
