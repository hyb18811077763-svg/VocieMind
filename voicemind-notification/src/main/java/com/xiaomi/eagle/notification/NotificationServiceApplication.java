package com.xiaomi.eagle.notification;

import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import org.springframework.amqp.core.Declarables;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * VoiceMind V2.1 独立站内信通知微服务（端口 8085）：
 * 独占 {@code notify_consume_log} 与 {@code notify_inbox_message} 表写权限，
 * 消费 RabbitMQ 报告发布事件并对外提供站内信列表与已读状态接口。
 */
@SpringBootApplication
public class NotificationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(NotificationServiceApplication.class, args);
    }

    @Bean
    @ConditionalOnProperty(prefix = "voicemind.notification", name = "consumer-enabled", havingValue = "true")
    public Declarables voicemindNotificationTopology(
            @Value("${voicemind.mq.quorum:true}") boolean quorumMode) {
        return RabbitMqTopology.fullDeclarables(quorumMode);
    }
}
