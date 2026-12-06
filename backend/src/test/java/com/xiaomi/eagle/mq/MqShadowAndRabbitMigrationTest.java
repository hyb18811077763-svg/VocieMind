package com.xiaomi.eagle.mq;

import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.collect.caifeng.CollectRabbitGateway;
import com.xiaomi.eagle.collect.caifeng.CollectResultRabbitConsumer;
import com.xiaomi.eagle.collect.caifeng.CollectResultService;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
import com.xiaomi.eagle.collect.micrawler.CollectTaskRabbitConsumer;
import com.xiaomi.eagle.collect.micrawler.CollectTaskRunner;
import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.official.projection.OfficialIndexRabbitGateway;
import com.xiaomi.eagle.official.projection.OfficialIndexRocketGateway;
import com.xiaomi.eagle.official.projection.OfficialNotifyPortRouter;
import com.xiaomi.eagle.official.projection.OfficialProjectionMessageHandler;
import com.xiaomi.eagle.official.projection.OfficialProjectionRabbitConsumer;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MqShadowAndRabbitMigrationTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<RabbitTemplate> providerOf(RabbitTemplate tpl) {
        ObjectProvider<RabbitTemplate> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(tpl);
        return p;
    }

    private static RabbitTemplate confirmedRabbitTemplate() {
        RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        Mockito.doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3, CorrelationData.class);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        return rabbitTemplate;
    }

    @Test
    void collectRabbitGatewayAndOfficialRouterSupportRabbitmqAndShadowModes() throws Exception {
        RabbitTemplate rabbitTemplate = confirmedRabbitTemplate();

        CollectRabbitGateway collectRabbit = new CollectRabbitGateway(providerOf(rabbitTemplate));
        assertThat(collectRabbit.available()).isTrue();
        assertThat(CollectRabbitGateway.resolveRoutingKey("voicemind-crawl-task"))
                .isEqualTo(RabbitMqTopology.RK_COLLECT_TASK);
        assertThat(CollectRabbitGateway.resolveRoutingKey("voicemind-crawl-result"))
                .isEqualTo(RabbitMqTopology.RK_COLLECT_RESULT);

        collectRabbit.send("voicemind-crawl-task", "k1", "{\"taskId\":1}");
        verify(rabbitTemplate).send(eq(RabbitMqTopology.EXCHANGE_COLLECT),
                eq(RabbitMqTopology.RK_COLLECT_TASK), any(Message.class), any(CorrelationData.class));

        OfficialIndexRocketGateway rocket = mock(OfficialIndexRocketGateway.class);
        when(rocket.available()).thenReturn(true);
        when(rocket.send("ok-1", "{}")).thenReturn("rocket-id-1");
        OfficialIndexRabbitGateway rabbitOfficial = new OfficialIndexRabbitGateway(providerOf(rabbitTemplate));

        OfficialNotifyPortRouter shadowRouter = new OfficialNotifyPortRouter(rocket, rabbitOfficial, "shadow");
        String shadowRes = shadowRouter.send("ok-1", "{}");
        assertThat(shadowRes).isEqualTo("rocket-id-1");
        verify(rocket).send("ok-1", "{}");
        verify(rabbitTemplate).send(eq(RabbitMqTopology.EXCHANGE_INGESTION),
                eq(RabbitMqTopology.RK_OFFICIAL_PROJECTION), any(Message.class), any(CorrelationData.class));

        OfficialNotifyPortRouter rabbitOnlyRouter = new OfficialNotifyPortRouter(rocket, rabbitOfficial, "rabbitmq");
        String rmqRes = rabbitOnlyRouter.send("ok-2", "{\"k\":2}");
        assertThat(rmqRes).startsWith("rmq-ok-2");
        verify(rocket, never()).send(eq("ok-2"), anyString());
    }

    @Test
    void threeRabbitConsumersHandleAckSteppedRetryAndDlqWithManualAck() throws Exception {
        RabbitTemplate rabbitTemplate = confirmedRabbitTemplate();
        CollectMessageCodec codec = mock(CollectMessageCodec.class);
        CollectTaskRunner runner = mock(CollectTaskRunner.class);
        CollectResultService resultService = mock(CollectResultService.class);
        OfficialProjectionMessageHandler projHandler = mock(OfficialProjectionMessageHandler.class);

        // 1) CollectTaskRabbitConsumer: ACK vs Stepped Retry
        CollectTaskMessage taskMsg = new CollectTaskMessage(
                1, "evt-task-1", 10L, 100L, "FULL", "JD", "https://example.com",
                100, null, 1L, "测试商品", "2026-12-06T01:00:00", 1);
        when(codec.decodeTask("{\"ok\":true}")).thenReturn(taskMsg);
        when(runner.handle(taskMsg)).thenReturn(true).thenReturn(false);

        CollectTaskRabbitConsumer taskConsumer = new CollectTaskRabbitConsumer(codec, runner, rabbitTemplate);
        Channel ch1 = mock(Channel.class);
        MessageProperties mp1 = new MessageProperties();
        mp1.setDeliveryTag(101L);
        taskConsumer.onMessage(new Message("{\"ok\":true}".getBytes(StandardCharsets.UTF_8), mp1), ch1);
        verify(ch1).basicAck(101L, false);

        MessageProperties mp1Retry = new MessageProperties();
        mp1Retry.setDeliveryTag(102L);
        taskConsumer.onMessage(new Message("{\"ok\":true}".getBytes(StandardCharsets.UTF_8), mp1Retry), ch1);
        verify(rabbitTemplate).send(eq(RabbitMqTopology.EXCHANGE_RETRY),
                eq(RabbitMqTopology.retryRoutingKey(RabbitMqTopology.RK_COLLECT_TASK, 0)),
                any(Message.class), any(CorrelationData.class));
        verify(ch1).basicAck(102L, false);
        verify(ch1, never()).basicNack(Mockito.anyLong(), Mockito.anyBoolean(), eq(true));

        // 2) CollectResultRabbitConsumer: ACK & Invalid JSON -> DLQ
        CollectResultMessage resMsg = new CollectResultMessage(
                1, "evt-res-1", 10L, 100L, "SUCCEEDED", "2026-12-06T01:05:00",
                "res-1", 1, 1, "JD", null, List.of(), null, null, 1);
        when(codec.decodeResult("{\"res\":1}")).thenReturn(resMsg);
        when(codec.decodeResult("bad")).thenThrow(new IllegalArgumentException("bad json"));
        when(resultService.handle(eq(resMsg), anyInt())).thenReturn(CollectResultService.Outcome.ACK);

        CollectResultRabbitConsumer resConsumer = new CollectResultRabbitConsumer(codec, resultService, rabbitTemplate);
        Channel ch2 = mock(Channel.class);
        MessageProperties mp2 = new MessageProperties();
        mp2.setDeliveryTag(201L);
        resConsumer.onMessage(new Message("{\"res\":1}".getBytes(StandardCharsets.UTF_8), mp2), ch2);
        verify(ch2).basicAck(201L, false);

        MessageProperties mp2Bad = new MessageProperties();
        mp2Bad.setDeliveryTag(202L);
        resConsumer.onMessage(new Message("bad".getBytes(StandardCharsets.UTF_8), mp2Bad), ch2);
        verify(rabbitTemplate).send(eq(RabbitMqTopology.EXCHANGE_DLX),
                eq(RabbitMqTopology.RK_COLLECT_RESULT + ".dlq"),
                any(Message.class), any(CorrelationData.class));
        verify(ch2).basicAck(202L, false);

        // 3) OfficialProjectionRabbitConsumer: ACK
        when(projHandler.handleBodies(anyList()))
                .thenReturn(new OfficialProjectionMessageHandler.Result(true, 1, 1, 0, null));
        OfficialProjectionRabbitConsumer projConsumer = new OfficialProjectionRabbitConsumer(projHandler, rabbitTemplate);
        Channel ch3 = mock(Channel.class);
        MessageProperties mp3 = new MessageProperties();
        mp3.setDeliveryTag(301L);
        projConsumer.onMessage(new Message("{\"k\":\"o1\"}".getBytes(StandardCharsets.UTF_8), mp3), ch3);
        verify(ch3).basicAck(301L, false);

        // 4) CollectTask & OfficialProjection 阶梯重试与 RocketMQ 回退开关校验
        when(runner.handle(any())).thenThrow(new IllegalStateException("worker transient error"));
        MessageProperties mp1Fail = new MessageProperties();
        mp1Fail.setDeliveryTag(103L);
        mp1Fail.setHeader(RabbitMqTopology.HEADER_RETRY_COUNT, 3);
        taskConsumer.onMessage(new Message("{\"ok\":true}".getBytes(StandardCharsets.UTF_8), mp1Fail), ch1);
        verify(rabbitTemplate).send(eq(RabbitMqTopology.EXCHANGE_DLX),
                eq(RabbitMqTopology.RK_COLLECT_TASK + ".dlq"),
                any(Message.class), any(CorrelationData.class));
        verify(ch1).basicAck(103L, false);

        OfficialIndexRocketGateway unavailableRocket = mock(OfficialIndexRocketGateway.class);
        when(unavailableRocket.available()).thenReturn(false);
        OfficialNotifyPortRouter rollbackRouter = new OfficialNotifyPortRouter(
                unavailableRocket, new OfficialIndexRabbitGateway(providerOf(rabbitTemplate)), "rocketmq");
        assertThat(rollbackRouter.available()).isFalse();
    }
}
