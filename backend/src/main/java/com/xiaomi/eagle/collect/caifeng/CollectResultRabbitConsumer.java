package com.xiaomi.eagle.collect.caifeng;

import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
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

/**
 * 采集结果回传 RabbitMQ 消费者（手动 ACK + 阶梯延迟重试 + 死信隔离）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.mq.collect.consumer", name = "rabbit-enabled", havingValue = "true")
public class CollectResultRabbitConsumer {

    private final CollectMessageCodec codec;
    private final CollectResultService resultService;
    private final RabbitTemplate rabbitTemplate;

    @RabbitListener(queues = RabbitMqTopology.Q_COLLECT_RESULT, ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        SteppedRetryHandler retry = new SteppedRetryHandler(new ReliableRabbitPublisher(rabbitTemplate));

        CollectResultMessage resultMsg;
        try {
            resultMsg = codec.decodeResult(body);
        } catch (Exception badContract) {
            retry.sendToDlqAndAck(message, channel, RabbitMqTopology.RK_COLLECT_RESULT,
                    "CONTRACT_INVALID:" + badContract.getMessage());
            return;
        }

        try {
            CollectResultService.Outcome outcome = resultService.handle(resultMsg, retry.retryCount(message));
            if (outcome == CollectResultService.Outcome.ACK) {
                channel.basicAck(tag, false);
            } else {
                retry.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_COLLECT_RESULT,
                        3, "RESULT_RECONSUME");
            }
        } catch (Exception transientErr) {
            log.warn("collect result rabbit consume error eventId={}: {}",
                    resultMsg.eventId(), transientErr.getMessage());
            retry.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_COLLECT_RESULT,
                    3, transientErr.getMessage());
        }
    }
}
