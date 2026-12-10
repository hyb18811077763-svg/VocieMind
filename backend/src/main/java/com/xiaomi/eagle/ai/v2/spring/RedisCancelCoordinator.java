package com.xiaomi.eagle.ai.v2.spring;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 跨实例取消协同器：通过 Redis Pub/Sub (vm:ai:cancel) 广播请求取消信号。
 */
@Slf4j
public class RedisCancelCoordinator implements MessageListener {

    public static final String CHANNEL_CANCEL = "vm:ai:cancel";

    private final StringRedisTemplate redisTemplate;
    private final Map<String, Consumer<String>> localHooks = new ConcurrentHashMap<>();

    public RedisCancelCoordinator(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void registerLocalHandler(String key, Consumer<String> cancelHandler) {
        if (cancelHandler != null) {
            localHooks.put(key, cancelHandler);
        }
    }

    public void publishCancel(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        invokeLocal(requestId);
        if (redisTemplate != null) {
            try {
                redisTemplate.convertAndSend(CHANNEL_CANCEL, requestId);
            } catch (Exception e) {
                log.warn("Redis Pub/Sub cancel broadcast warning requestId={}: {}", requestId, e.getMessage());
            }
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String requestId = new String(message.getBody(), StandardCharsets.UTF_8).trim();
        if (!requestId.isBlank()) {
            invokeLocal(requestId);
        }
    }

    private void invokeLocal(String requestId) {
        for (Consumer<String> hook : localHooks.values()) {
            try {
                hook.accept(requestId);
            } catch (Exception e) {
                log.debug("local cancel hook error: {}", e.getMessage());
            }
        }
    }
}
