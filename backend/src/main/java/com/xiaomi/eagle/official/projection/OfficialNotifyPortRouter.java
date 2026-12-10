package com.xiaomi.eagle.official.projection;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 官方投影通知传输路由器：支持 rocketmq / rabbitmq / shadow（双写验证）。
 */
@Slf4j
@Primary
@Component
public class OfficialNotifyPortRouter implements OfficialNotifyPort {

    private final OfficialIndexRocketGateway rocketGateway;
    private final OfficialIndexRabbitGateway rabbitGateway;
    private final String transport;

    @Autowired
    public OfficialNotifyPortRouter(
            ObjectProvider<OfficialIndexRocketGateway> rocketGatewayProvider,
            ObjectProvider<OfficialIndexRabbitGateway> rabbitGatewayProvider,
            @Value("${eagle.mq.official.transport:rabbitmq}") String transport) {
        this(rocketGatewayProvider.getIfAvailable(), rabbitGatewayProvider.getIfAvailable(), transport);
    }

    public OfficialNotifyPortRouter(
            OfficialIndexRocketGateway rocketGateway,
            OfficialIndexRabbitGateway rabbitGateway,
            String transport) {
        this.rocketGateway = rocketGateway;
        this.rabbitGateway = rabbitGateway;
        this.transport = transport;
    }

    @Override
    public boolean available() {
        if ("rabbitmq".equalsIgnoreCase(transport)) {
            return rabbitGateway != null && rabbitGateway.available();
        }
        if ("shadow".equalsIgnoreCase(transport)) {
            return (rocketGateway != null && rocketGateway.available())
                    || (rabbitGateway != null && rabbitGateway.available());
        }
        return rocketGateway != null && rocketGateway.available();
    }

    @Override
    public String send(String key, String body) throws Exception {
        if ("rabbitmq".equalsIgnoreCase(transport)) {
            if (rabbitGateway == null) {
                throw new IllegalStateException("OfficialIndexRabbitGateway 不可用");
            }
            return rabbitGateway.send(key, body);
        }
        if ("shadow".equalsIgnoreCase(transport)) {
            String rocketMsgId = null;
            if (rocketGateway != null && rocketGateway.available()) {
                rocketMsgId = rocketGateway.send(key, body);
            }
            String rabbitMsgId = null;
            if (rabbitGateway != null && rabbitGateway.available()) {
                try {
                    rabbitMsgId = rabbitGateway.send(key, body);
                } catch (Exception shadowErr) {
                    log.warn("official projection shadow RabbitMQ publish warning key={}: {}",
                            key, shadowErr.getMessage());
                }
            }
            return rocketMsgId != null ? rocketMsgId : rabbitMsgId;
        }
        if (rocketGateway == null) {
            throw new IllegalStateException("OfficialIndexRocketGateway 不可用");
        }
        return rocketGateway.send(key, body);
    }
}
