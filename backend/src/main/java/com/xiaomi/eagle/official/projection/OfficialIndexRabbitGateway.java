package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.contract.mq.ReliableRabbitPublisher;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 官方投影 ES 同步通知 RabbitMQ 网关。
 */
@Component
public class OfficialIndexRabbitGateway implements OfficialNotifyPort {

    private final ObjectProvider<RabbitTemplate> rabbitTemplateProvider;

    public OfficialIndexRabbitGateway(ObjectProvider<RabbitTemplate> rabbitTemplateProvider) {
        this.rabbitTemplateProvider = rabbitTemplateProvider;
    }

    @Override
    public boolean available() {
        return rabbitTemplateProvider.getIfAvailable() != null;
    }

    @Override
    public String send(String key, String body) throws Exception {
        RabbitTemplate template = rabbitTemplateProvider.getIfAvailable();
        if (template == null) {
            throw new IllegalStateException("RabbitTemplate 不可用");
        }
        ReliableRabbitPublisher publisher = new ReliableRabbitPublisher(template);
        publisher.publish(RabbitMqTopology.EXCHANGE_INGESTION, RabbitMqTopology.RK_OFFICIAL_PROJECTION,
                key, key, body, Map.of("source", "official-projection"));
        return "rmq-" + (key == null ? System.currentTimeMillis() : key);
    }
}
