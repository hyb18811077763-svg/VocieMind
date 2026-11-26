package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * RocketMQ 生产端。
 *
 * <p>不把生产者做成启动即失败的 Bean：Broker 没起来时应用仍要能启动、能提交批次，
 * 消息留在 Outbox 里等 Broker 恢复后补发。发送失败抛异常交由 Outbox 记账重试。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectRocketGateway {

    private final CollectV3Properties properties;
    private final AtomicReference<DefaultMQProducer> producer = new AtomicReference<>();

    /** 生产者当前是否可用（不会主动连接，只反映最近一次启动结果）。 */
    public boolean available() {
        DefaultMQProducer p = producer.get();
        return p != null;
    }

    /** 发送成功返回；不可用或未确认时抛异常，由调用方走重试/最终失败。 */
    public void send(String topic, String key, String body) throws Exception {
        DefaultMQProducer p = ensureProducer();
        if (p == null) {
            throw new IllegalStateException("RocketMQ 生产者不可用（NameServer "
                    + properties.getRocketmq().getNameServer() + " 未连通）");
        }
        Message message = new Message(topic, null, key, body.getBytes(StandardCharsets.UTF_8));
        SendResult result = p.send(message);
        if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("消息发送未确认: " + (result == null ? "null" : result.getSendStatus()));
        }
    }

    /** 惰性启动：第一次发送或可用性检查时尝试连接，失败不抛给调用方。 */
    private synchronized DefaultMQProducer ensureProducer() {
        if (producer.get() != null) {
            return producer.get();
        }
        try {
            DefaultMQProducer p = new DefaultMQProducer(properties.getRocketmq().getProducerGroup());
            p.setNamesrvAddr(properties.getRocketmq().getNameServer());
            p.setSendMsgTimeout(5000);
            p.setRetryTimesWhenSendFailed(1);
            p.start();
            producer.set(p);
            log.info("RocketMQ 生产者已启动: namesrv={} group={}", properties.getRocketmq().getNameServer(),
                    properties.getRocketmq().getProducerGroup());
            return p;
        } catch (Exception e) {
            log.warn("RocketMQ 生产者启动失败，稍后由 Outbox 重试: {}", e.getMessage());
            return null;
        }
    }

    @PreDestroy
    public void shutdown() {
        DefaultMQProducer p = producer.getAndSet(null);
        if (p != null) {
            p.shutdown();
        }
    }
}
