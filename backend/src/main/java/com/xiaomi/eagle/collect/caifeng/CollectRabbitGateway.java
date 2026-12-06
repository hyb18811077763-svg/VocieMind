package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.contract.CollectTransportPort;
import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.contract.mq.ReliableRabbitPublisher;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 采集任务与结果 RabbitMQ 网关：
 * - topic 包含 result 时路由至 {@link RabbitMqTopology#RK_COLLECT_RESULT}
 * - 其余路由至 {@link RabbitMqTopology#RK_COLLECT_TASK}
 */
@Component
public class CollectRabbitGateway implements CollectTransportPort {

    private final ObjectProvider<RabbitTemplate> rabbitTemplateProvider;

    public CollectRabbitGateway(ObjectProvider<RabbitTemplate> rabbitTemplateProvider) {
        this.rabbitTemplateProvider = rabbitTemplateProvider;
    }

    @Override
    public boolean available() {
        return rabbitTemplateProvider.getIfAvailable() != null;
    }

    @Override
    public void send(String topic, String key, String body) throws Exception {
        RabbitTemplate template = rabbitTemplateProvider.getIfAvailable();
        if (template == null) {
            throw new IllegalStateException("RabbitTemplate 不可用");
        }
        String routingKey = resolveRoutingKey(topic);
        ReliableRabbitPublisher publisher = new ReliableRabbitPublisher(template);
        publisher.publish(RabbitMqTopology.EXCHANGE_COLLECT, routingKey, key, key, body,
                Map.of("legacyTopic", topic == null ? "" : topic));
    }

    @Override
    public String transportName() {
        return "rabbitmq";
    }

    public static String resolveRoutingKey(String topic) {
        if (topic != null && topic.toLowerCase().contains("result")) {
            return RabbitMqTopology.RK_COLLECT_RESULT;
        }
        return RabbitMqTopology.RK_COLLECT_TASK;
    }
}
