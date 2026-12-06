package com.xiaomi.eagle.official.projection;

import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.contract.mq.ReliableRabbitPublisher;
import com.xiaomi.eagle.contract.mq.SteppedRetryHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 官方投影 ES 同步 RabbitMQ 消费者（手动 ACK + 阶梯延迟重试 + 死信隔离）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.mq.official.consumer", name = "rabbit-enabled", havingValue = "true")
public class OfficialProjectionRabbitConsumer {

    private final OfficialProjectionMessageHandler handler;
    private final RabbitTemplate rabbitTemplate;

    @RabbitListener(queues = RabbitMqTopology.Q_OFFICIAL_PROJECTION, ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        SteppedRetryHandler retry = new SteppedRetryHandler(new ReliableRabbitPublisher(rabbitTemplate));
        try {
            OfficialProjectionMessageHandler.Result result = handler.handleBodies(List.of(body));
            if (result.ack()) {
                channel.basicAck(tag, false);
            } else {
                retry.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_OFFICIAL_PROJECTION,
                        3, "OFFICIAL_PROJECTION_RETRY");
            }
        } catch (Exception e) {
            log.warn("official projection rabbit consume error: {}", e.getMessage());
            retry.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_OFFICIAL_PROJECTION,
                    3, e.getMessage());
        }
    }
}
