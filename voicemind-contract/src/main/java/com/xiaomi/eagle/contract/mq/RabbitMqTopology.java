package com.xiaomi.eagle.contract.mq;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;

import java.util.HashMap;
import java.util.Map;

/**
 * 全平台 RabbitMQ 拓扑常量与声明构造器（主队列 + 10s/1m/5m 阶梯延迟队列 + 死信队列）。
 */
public final class RabbitMqTopology {

    public static final String EXCHANGE_REPORT = "vm.report";
    public static final String EXCHANGE_COLLECT = "vm.collect";
    public static final String EXCHANGE_INGESTION = "vm.ingestion";
    public static final String EXCHANGE_RETRY = "vm.retry";
    public static final String EXCHANGE_DLX = "vm.dlx";

    public static final String RK_REPORT_PUBLISHED = "report.published.v1";
    public static final String RK_COLLECT_TASK = "collect.task.requested.v1";
    public static final String RK_COLLECT_RESULT = "collect.result.received.v1";
    public static final String RK_OFFICIAL_PROJECTION = "official.projection.requested.v1";

    public static final String Q_REPORT_INBOX = "vm.notification.report-published.q";
    public static final String Q_COLLECT_TASK = "vm.collect.worker.task.q";
    public static final String Q_COLLECT_RESULT = "vm.collect.result.q";
    public static final String Q_OFFICIAL_PROJECTION = "vm.ingestion.projection.q";

    public static final String HEADER_RETRY_COUNT = "x-retry-count";
    public static final String HEADER_EVENT_ID = "x-event-id";
    public static final String HEADER_ATTEMPT_ID = "x-attempt-id";
    public static final String HEADER_TRACE_ID = "x-trace-id";
    public static final String HEADER_ERROR_REASON = "x-error-reason";

    public static final long[] RETRY_DELAYS_MS = {10_000L, 60_000L, 300_000L};
    public static final String[] RETRY_SUFFIXES = {"10s", "1m", "5m"};

    private RabbitMqTopology() {
    }

    public static String retryQueueName(String mainQueue, int tierIndex) {
        int idx = Math.max(0, Math.min(tierIndex, RETRY_SUFFIXES.length - 1));
        return mainQueue + ".retry." + RETRY_SUFFIXES[idx];
    }

    public static String retryRoutingKey(String mainRoutingKey, int tierIndex) {
        int idx = Math.max(0, Math.min(tierIndex, RETRY_SUFFIXES.length - 1));
        return mainRoutingKey + ".retry." + RETRY_SUFFIXES[idx];
    }

    public static String dlqName(String mainQueue) {
        return mainQueue + ".dlq";
    }

    public static String dlqRoutingKey(String mainRoutingKey) {
        return mainRoutingKey + ".dlq";
    }

    /**
     * 声明完整拓扑。{@code quorumMode=true} 时主队列与 DLQ 采用 RabbitMQ 3.x quorum 类型，
     * 重试等待队列采用 classic durable + 固定 TTL + DLX 回流主队列（确保 quorum 下不丢死信）。
     */
    public static Declarables fullDeclarables(boolean quorumMode) {
        TopicExchange reportEx = new TopicExchange(EXCHANGE_REPORT, true, false);
        TopicExchange collectEx = new TopicExchange(EXCHANGE_COLLECT, true, false);
        TopicExchange ingestionEx = new TopicExchange(EXCHANGE_INGESTION, true, false);
        DirectExchange retryEx = new DirectExchange(EXCHANGE_RETRY, true, false);
        DirectExchange dlxEx = new DirectExchange(EXCHANGE_DLX, true, false);

        java.util.List<org.springframework.amqp.core.Declarable> list = new java.util.ArrayList<>();
        list.add(reportEx);
        list.add(collectEx);
        list.add(ingestionEx);
        list.add(retryEx);
        list.add(dlxEx);

        addPipeline(list, reportEx, retryEx, dlxEx, Q_REPORT_INBOX, RK_REPORT_PUBLISHED, quorumMode);
        addPipeline(list, collectEx, retryEx, dlxEx, Q_COLLECT_TASK, RK_COLLECT_TASK, quorumMode);
        addPipeline(list, collectEx, retryEx, dlxEx, Q_COLLECT_RESULT, RK_COLLECT_RESULT, quorumMode);
        addPipeline(list, ingestionEx, retryEx, dlxEx, Q_OFFICIAL_PROJECTION, RK_OFFICIAL_PROJECTION, quorumMode);
        return new Declarables(list);
    }

    private static void addPipeline(java.util.List<org.springframework.amqp.core.Declarable> out,
                                    TopicExchange mainEx,
                                    DirectExchange retryEx,
                                    DirectExchange dlxEx,
                                    String mainQueue,
                                    String routingKey,
                                    boolean quorumMode) {
        Queue main = buildMainOrDlq(mainQueue, dlxEx.getName(), dlqRoutingKey(routingKey), quorumMode);
        Queue dlq = buildMainOrDlq(dlqName(mainQueue), null, null, quorumMode);
        out.add(main);
        out.add(dlq);
        out.add(BindingBuilder.bind(main).to(mainEx).with(routingKey));
        out.add(BindingBuilder.bind(dlq).to(dlxEx).with(dlqRoutingKey(routingKey)));

        for (int i = 0; i < RETRY_DELAYS_MS.length; i++) {
            Map<String, Object> args = new HashMap<>();
            args.put("x-message-ttl", RETRY_DELAYS_MS[i]);
            args.put("x-dead-letter-exchange", mainEx.getName());
            args.put("x-dead-letter-routing-key", routingKey);
            Queue retryQ = QueueBuilder.durable(retryQueueName(mainQueue, i)).withArguments(args).build();
            Binding retryBinding = BindingBuilder.bind(retryQ).to(retryEx)
                    .with(retryRoutingKey(routingKey, i));
            out.add(retryQ);
            out.add(retryBinding);
        }
    }

    private static Queue buildMainOrDlq(String queueName, String dlx, String dlxRoutingKey, boolean quorumMode) {
        Map<String, Object> args = new HashMap<>();
        if (quorumMode) {
            args.put("x-queue-type", "quorum");
            args.put("x-delivery-limit", 20);
        }
        if (dlx != null) {
            args.put("x-dead-letter-exchange", dlx);
            args.put("x-dead-letter-routing-key", dlxRoutingKey);
            if (quorumMode) {
                args.put("x-dead-letter-strategy", "at-least-once");
                args.put("x-overflow", "reject-publish");
            }
        }
        return QueueBuilder.durable(queueName).withArguments(args).build();
    }
}
