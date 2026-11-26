package com.xiaomi.eagle.official.projection;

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
 * 投影通知生产端（RocketMQ 裸客户端）。
 *
 * <p>不复用 {@code CollectRocketGateway}：那个绑采集层开关、producerGroup 也是采集的。
 * 实现照抄它的成熟做法（惰性启动、AtomicReference、@PreDestroy、SEND_OK 校验），换 group/topic。
 *
 * <p>发送失败<b>不阻塞</b>接收/对账：状态已 CAS 成 PROJ_CLAIMED，租约到期后会被重新扫描补投。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialIndexRocketGateway implements OfficialNotifyPort {

    private final OfficialProjectionProperties properties;
    private final AtomicReference<DefaultMQProducer> producer = new AtomicReference<>();

    @Override
    public boolean available() {
        return producer.get() != null;
    }

    @Override
    public String send(String key, String body) throws Exception {
        DefaultMQProducer p = ensureProducer();
        if (p == null) {
            throw new IllegalStateException("RocketMQ 生产者不可用（NameServer "
                    + properties.getNameServer() + " 未连通）");
        }
        Message message = new Message(properties.getTopic(), null, key, body.getBytes(StandardCharsets.UTF_8));
        SendResult result = p.send(message);
        if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("通知发送未确认: "
                    + (result == null ? "null" : result.getSendStatus()));
        }
        return result.getMsgId();
    }

    private synchronized DefaultMQProducer ensureProducer() {
        DefaultMQProducer existing = producer.get();
        if (existing != null) {
            return existing;
        }
        try {
            DefaultMQProducer p = new DefaultMQProducer(properties.getProducerGroup());
            p.setNamesrvAddr(properties.getNameServer());
            p.setSendMsgTimeout(5000);
            p.setRetryTimesWhenSendFailed(1);
            p.start();
            producer.set(p);
            log.info("official 投影生产者已启动 namesrv={} group={} topic={}", properties.getNameServer(),
                    properties.getProducerGroup(), properties.getTopic());
            return p;
        } catch (Exception e) {
            log.warn("official 投影生产者启动失败（下轮补投）: {}", e.getMessage());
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
