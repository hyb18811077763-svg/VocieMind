package com.xiaomi.eagle.collect.micrawler;

import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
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
 * 采集任务 RabbitMQ 消费者（手动 ACK + 阶梯延迟重试 + 死信隔离）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.mq.collect.consumer", name = "rabbit-enabled", havingValue = "true")
public class CollectTaskRabbitConsumer {

    private final CollectMessageCodec codec;
    private final CollectTaskRunner runner;
    private final RabbitTemplate rabbitTemplate;

    @RabbitListener(queues = RabbitMqTopology.Q_COLLECT_TASK, ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        SteppedRetryHandler retry = new SteppedRetryHandler(new ReliableRabbitPublisher(rabbitTemplate));

        CollectTaskMessage taskMsg;
        try {
            taskMsg = codec.decodeTask(body);
        } catch (Exception badContract) {
            retry.sendToDlqAndAck(message, channel, RabbitMqTopology.RK_COLLECT_TASK,
                    "CONTRACT_INVALID:" + badContract.getMessage());
            return;
        }

        try {
            boolean ack = runner.handle(taskMsg);
            if (ack) {
                channel.basicAck(tag, false);
            } else {
                retry.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_COLLECT_TASK,
                        3, "TASK_RUNNER_RETRY");
            }
        } catch (Exception transientErr) {
            log.warn("collect task rabbit consume error key={}: {}", taskMsg.taskId(), transientErr.getMessage());
            retry.handleRetryOrDlq(message, channel, RabbitMqTopology.RK_COLLECT_TASK,
                    3, transientErr.getMessage());
        }
    }
}
