package com.xiaomi.eagle.ai.prompt;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import com.xiaomi.eagle.config.NacosAiProperties;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Nacos 配置只读订阅器：拉取 + 监听两份文档，绝不发布、不删除、不注册服务。
 *
 * <p>并发模型：所有解析/校验/发布都在专用单线程上串行执行，回调与初始拉取不会互相覆盖；
 * 如果初始拉取期间已经收到回调（说明服务端内容比同步返回值更新），注册完成后会再取一次，
 * 以服务端最新值为准，避免旧初始值覆盖新推送。
 *
 * <p>失败语义：拉取失败只标记连接状态，保留最后有效快照；非法/空内容整份拒绝；
 * SDK 自带本地容错缓存，「没抛异常」不等于「服务端此刻可达」，所以状态只按实际调用结果更新。
 */
@Slf4j
public class NacosAiConfigSubscriber implements AutoCloseable {

    private final ConfigService configService;
    private final NacosAiProperties properties;
    private final AiConfigManager manager;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "eagle-nacos-config");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, Listener> listeners = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public NacosAiConfigSubscriber(ConfigService configService, NacosAiProperties properties,
                                   AiConfigManager manager) {
        this.configService = configService;
        this.properties = properties;
        this.manager = manager;
    }

    /** 异步启动：两份各最多 fetchTimeout，最坏约 2×timeout，但不会无限阻塞主线程。 */
    public void start() {
        if (!started.compareAndSet(false, true) || closed.get()) {
            return;
        }
        executor.execute(() -> {
            subscribe(properties.getPromptsDataId(), true);
            subscribe(properties.getRuntimeDataId(), false);
        });
    }

    private void subscribe(String dataId, boolean prompts) {
        if (closed.get()) {
            return;
        }
        long timeout = properties.effectiveTimeoutMs();
        AtomicBoolean callbackSeen = new AtomicBoolean(false);
        Listener listener = new Listener() {
            @Override
            public ExecutorService getExecutor() {
                return executor;
            }

            @Override
            public void receiveConfigInfo(String configInfo) {
                callbackSeen.set(true);
                apply(dataId, prompts, configInfo);
            }
        };
        try {
            String initial = configService.getConfigAndSignListener(dataId,
                    properties.getGroup(), timeout, listener);
            listeners.put(dataId, listener);
            manager.markConnectionUp();
            if (initial != null && !initial.isBlank()) {
                apply(dataId, prompts, initial);
            } else {
                log.warn("nacos.config empty dataId={} group={}", dataId, properties.getGroup());
                // 空内容当作拒绝处理：保留上一有效版本（首次则为本地默认），不理解为关闭 AI。
                apply(dataId, prompts, "");
            }
            if (callbackSeen.get()) {
                // 初始化与回调竞态：注册完成后再取一次，以服务端最新值为准。
                String latest = configService.getConfig(dataId, properties.getGroup(), timeout);
                if (latest != null && !latest.isBlank()) {
                    apply(dataId, prompts, latest);
                }
            }
        } catch (NacosException e) {
            String reason = e.getErrCode() == NacosException.NO_RIGHT
                    || e.getErrCode() == 403 ? "AUTH_FAILED" : "CONNECT_FAILED";
            log.warn("nacos.config subscribe failed dataId={} reason={} errCode={}",
                    dataId, reason, e.getErrCode());
            manager.markConnectionDown(reason);
        } catch (RuntimeException e) {
            log.warn("nacos.config subscribe error dataId={} type={}", dataId,
                    e.getClass().getSimpleName());
            manager.markConnectionDown("CONNECT_FAILED");
        }
    }

    private void apply(String dataId, boolean prompts, String content) {
        if (closed.get()) {
            return;
        }
        AiConfigManager.ApplyResult result = prompts
                ? manager.applyPrompts(content)
                : manager.applyRuntime(content);
        if (!result.applied() && result.reason() != null && !"IDEMPOTENT".equals(result.reason())) {
            log.warn("nacos.config rejected dataId={} reason={}", dataId, result.reason());
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        listeners.forEach((dataId, listener) -> {
            try {
                configService.removeListener(dataId, properties.getGroup(), listener);
            } catch (RuntimeException e) {
                log.warn("nacos.config removeListener failed dataId={}", dataId);
            }
        });
        listeners.clear();
        executor.shutdownNow();
    }
}
