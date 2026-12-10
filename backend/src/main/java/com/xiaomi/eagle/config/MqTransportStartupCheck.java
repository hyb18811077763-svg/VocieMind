package com.xiaomi.eagle.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时打印并校验「有效消息传输配置」，避免 application.yml、IDE 参数和启动脚本三处不一致。
 *
 * <p>盘点口径：transport=rabbitmq 时，若采集/官方通道已启用但对应 rabbit 消费者没开，消息会被生产却无人消费；
 * 这里显式告警，不自动改变开关（是否消费必须由部署决定）。
 */
@Slf4j
@Component
@Order(5)
public class MqTransportStartupCheck implements ApplicationRunner {

    @Value("${eagle.mq.collect.transport:rabbitmq}")
    private String collectTransport;
    @Value("${eagle.mq.official.transport:rabbitmq}")
    private String officialTransport;
    @Value("${eagle.mq.collect.consumer.rabbit-enabled:false}")
    private boolean collectRabbitConsumer;
    @Value("${eagle.mq.official.consumer.rabbit-enabled:false}")
    private boolean officialRabbitConsumer;
    @Value("${eagle.collect.v3.enabled:false}")
    private boolean collectEnabled;
    @Value("${eagle.nlp.official.enabled:false}")
    private boolean officialEnabled;

    @Override
    public void run(ApplicationArguments args) {
        log.info("mq.effective collectTransport={} officialTransport={} collectRabbitConsumer={} officialRabbitConsumer={}",
                collectTransport, officialTransport, collectRabbitConsumer, officialRabbitConsumer);
        if (!isSupported(collectTransport) || !isSupported(officialTransport)) {
            log.warn("mq.transport unsupported value collect={} official={}（支持 rabbitmq/rocketmq/shadow）",
                    collectTransport, officialTransport);
        }
        if (collectEnabled && "rabbitmq".equalsIgnoreCase(collectTransport) && !collectRabbitConsumer) {
            log.warn("mq.collect rabbitmq 已启用生产，但 eagle.mq.collect.consumer.rabbit-enabled=false，"
                    + "采集任务/结果将无人消费");
        }
        if (officialEnabled && "rabbitmq".equalsIgnoreCase(officialTransport) && !officialRabbitConsumer) {
            log.warn("mq.official rabbitmq 已启用生产，但 eagle.mq.official.consumer.rabbit-enabled=false，"
                    + "正式投影消息将无人消费");
        }
    }

    private static boolean isSupported(String transport) {
        return "rabbitmq".equalsIgnoreCase(transport)
                || "rocketmq".equalsIgnoreCase(transport)
                || "shadow".equalsIgnoreCase(transport);
    }
}
