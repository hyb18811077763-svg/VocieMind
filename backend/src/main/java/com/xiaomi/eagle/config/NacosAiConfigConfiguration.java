package com.xiaomi.eagle.config;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.NacosAiConfigSubscriber;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import java.util.Properties;

/**
 * 只在 {@code eagle.nacos.enabled=true} 时创建 Nacos 客户端；默认关闭时不连任何远端。
 *
 * <p>连接参数全部来自环境变量映射的 {@link NacosAiProperties}；
 * 不打印 Properties（含密码），不发布配置，不注册服务，不做服务发现。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "eagle.nacos", name = "enabled", havingValue = "true")
public class NacosAiConfigConfiguration {

    /**
     * 生命周期包装：启动时异步订阅，关闭时移除 listener 并关客户端。
     * 构造失败（地址不可解析等）不阻断应用启动，状态显示连接失败并继续用本地/最后有效快照。
     */
    @Bean
    public NacosAiLifecycle nacosAiLifecycle(NacosAiProperties properties, AiConfigManager manager) {
        String problem = properties.bootstrapProblem();
        if (problem != null) {
            log.error("nacos.config bootstrap invalid: 启用但 serverAddr/namespace 缺失或超时越界");
            manager.markBootstrapInvalid(problem);
            return NacosAiLifecycle.noop();
        }
        ConfigService service;
        try {
            service = NacosFactory.createConfigService(connectionProperties(properties));
        } catch (Exception e) {
            log.error("nacos.config client create failed type={}", e.getClass().getSimpleName());
            manager.markConnectionDown("CONNECT_FAILED");
            return NacosAiLifecycle.noop();
        }
        NacosAiConfigSubscriber subscriber = new NacosAiConfigSubscriber(service, properties, manager);
        return new NacosAiLifecycle(subscriber, service);
    }

    /** 只放连接身份；日志与状态接口都不输出这个对象。 */
    private Properties connectionProperties(NacosAiProperties properties) {
        Properties props = new Properties();
        props.setProperty("serverAddr", properties.getServerAddr());
        props.setProperty("namespace", properties.getNamespace());
        if (StringUtils.hasText(properties.getUsername())) {
            props.setProperty("username", properties.getUsername());
        }
        if (StringUtils.hasText(properties.getPassword())) {
            props.setProperty("password", properties.getPassword());
        }
        return props;
    }

    /** SmartLifecycle：在 Web 容器就绪前后启动订阅都安全，关闭时按顺序释放资源。 */
    public static class NacosAiLifecycle implements SmartLifecycle {

        private final NacosAiConfigSubscriber subscriber;
        private final ConfigService service;
        private volatile boolean running;

        NacosAiLifecycle(NacosAiConfigSubscriber subscriber, ConfigService service) {
            this.subscriber = subscriber;
            this.service = service;
        }

        static NacosAiLifecycle noop() {
            return new NacosAiLifecycle(null, null);
        }

        @Override
        public void start() {
            if (subscriber != null) {
                subscriber.start();
            }
            running = true;
        }

        @Override
        public void stop() {
            if (subscriber != null) {
                subscriber.close();
            }
            if (service != null) {
                try {
                    service.shutDown();
                } catch (Exception e) {
                    log.warn("nacos.config shutdown failed type={}", e.getClass().getSimpleName());
                }
            }
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }
}
