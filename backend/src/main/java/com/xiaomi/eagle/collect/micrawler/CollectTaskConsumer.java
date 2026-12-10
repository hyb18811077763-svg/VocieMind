package com.xiaomi.eagle.collect.micrawler;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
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
 * 员工侧任务消费者。
 *
 * <p>同一消费者组 + 有限并发（默认 2 个线程）：组内多实例分摊任务，
 * 重复投递靠执行记录去重。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectTaskConsumer implements SmartLifecycle {

    private final CollectMessageCodec codec;
    private final CollectTaskRunner runner;
    private final CollectV3Properties properties;

    @Value("${eagle.mq.collect.transport:rabbitmq}")
    private String transportMode = "rabbitmq";

    private DefaultMQPushConsumer consumer;
    private volatile boolean running;

    @Override
    public void start() {
        if ("rabbitmq".equalsIgnoreCase(transportMode)) {
            log.info("采集任务消费者已切换至 RabbitMQ，跳过 RocketMQ 拉取");
            return;
        }
        if (!properties.getRocketmq().isConsumersEnabled()) {
            log.info("任务消费者未启用（consumers-enabled=false）");
            return;
        }
        startConsumer();
    }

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
            int threads = Math.max(properties.getEmployee().getConsumerThreads(), 1);
            DefaultMQPushConsumer c = new DefaultMQPushConsumer(CollectContracts.CONSUMER_GROUP_EMPLOYEE);
            c.setNamesrvAddr(properties.getRocketmq().getNameServer());
            c.setConsumeThreadMin(1);
            c.setConsumeThreadMax(threads);
            c.setConsumeMessageBatchMaxSize(1);
            c.subscribe(CollectContracts.TOPIC_TASK, "*");
            c.registerMessageListener((MessageListenerConcurrently) (msgs, context) -> onMessages(msgs));
            c.start();
            this.consumer = c;
            this.running = true;
            log.info("员工任务消费者已启动: topic={} group={} threads={}", CollectContracts.TOPIC_TASK,
                    CollectContracts.CONSUMER_GROUP_EMPLOYEE, threads);
        } catch (Exception e) {
            log.warn("任务消费者启动失败，稍后重试: {}", e.getMessage());
        }
    }

    private ConsumeConcurrentlyStatus onMessages(List<MessageExt> msgs) {
        for (MessageExt m : msgs) {
            String body = new String(m.getBody(), StandardCharsets.UTF_8);
            try {
                CollectTaskMessage message = codec.decodeTask(body);
                log.info("收到任务消息: taskId={} batchId={} source={} target={} reconsume={}",
                        message.taskId(), message.batchId(), message.source(), message.target(),
                        m.getReconsumeTimes());
                if (!runner.handle(message)) {
                    // 任务还在别人的租约里：不能确认，否则这条任务永远不会再被投递
                    log.info("任务租约未到期，稍后重投: taskId={}", message.taskId());
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            } catch (com.xiaomi.eagle.common.BusinessException contract) {
                log.error("任务消息不符合契约，跳过: msgId={} reason={}", m.getMsgId(), contract.getMessage());
            } catch (Exception e) {
                log.error("任务处理异常，稍后重投: msgId={}", m.getMsgId(), e);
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
