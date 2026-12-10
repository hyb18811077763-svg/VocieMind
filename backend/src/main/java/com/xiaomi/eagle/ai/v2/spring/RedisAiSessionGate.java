package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.Optional;

/**
 * 分布式单飞门（Lua 原子抢占 + 仅归属者释放）。
 * 当 Redis 未启用时平滑回退到进程内 {@link AiSessionGate}。
 */
@Slf4j
public class RedisAiSessionGate extends AiSessionGate {

    private static final String KEY_PREFIX = "vm:ai:inflight:";

    private static final DefaultRedisScript<Long> ACQUIRE_LUA = new DefaultRedisScript<>(
            "if redis.call('exists', KEYS[1]) == 0 then "
                    + "redis.call('set', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2])) return 1 "
                    + "else return 0 end", Long.class);

    private static final DefaultRedisScript<Long> RELEASE_LUA = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) else return 0 end", Long.class);

    private static final DefaultRedisScript<Long> RENEW_LUA = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('expire', KEYS[1], tonumber(ARGV[2])) else return 0 end", Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long ttlSeconds;

    public RedisAiSessionGate(StringRedisTemplate redisTemplate, long ttlSeconds) {
        this.redisTemplate = redisTemplate;
        this.ttlSeconds = Math.max(30L, ttlSeconds);
    }

    @Override
    public boolean acquire(String ownerHash, String sessionId, String requestId) {
        if (redisTemplate == null) {
            return super.acquire(ownerHash, sessionId, requestId);
        }
        String key = redisKey(ownerHash, sessionId);
        Long res;
        try {
            res = redisTemplate.execute(ACQUIRE_LUA, List.of(key), requestId, String.valueOf(ttlSeconds));
        } catch (RuntimeException e) {
            // 多副本下 Redis 不可用时不能放行新执行：返回可重试的 503，由客户端稍后重试。
            throw new BusinessException(503, "AI_RUNTIME_UNAVAILABLE: 会话单飞门暂不可用，请稍后重试");
        }
        boolean ok = res != null && res == 1L;
        if (ok) {
            super.acquire(ownerHash, sessionId, requestId);
        }
        return ok;
    }

    @Override
    public void release(String ownerHash, String sessionId, String requestId) {
        super.release(ownerHash, sessionId, requestId);
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LUA, List.of(redisKey(ownerHash, sessionId)), requestId);
        } catch (Exception e) {
            log.warn("Redis SessionGate release warning key={}: {}", redisKey(ownerHash, sessionId), e.getMessage());
        }
    }

    @Override
    public boolean renew(String ownerHash, String sessionId, String requestId, long ttlSeconds) {
        if (redisTemplate == null) {
            return super.renew(ownerHash, sessionId, requestId, ttlSeconds);
        }
        try {
            Long res = redisTemplate.execute(RENEW_LUA, List.of(redisKey(ownerHash, sessionId)),
                    requestId, String.valueOf(Math.max(30L, ttlSeconds)));
            return res != null && res == 1L;
        } catch (RuntimeException e) {
            log.warn("Redis SessionGate renew warning key={}: {}", redisKey(ownerHash, sessionId), e.getMessage());
            return false;
        }
    }

    @Override
    public Optional<String> activeRequest(String ownerHash, String sessionId) {
        if (redisTemplate == null) {
            return super.activeRequest(ownerHash, sessionId);
        }
        try {
            String val = redisTemplate.opsForValue().get(redisKey(ownerHash, sessionId));
            return val == null || val.isBlank() ? Optional.empty() : Optional.of(val);
        } catch (RuntimeException e) {
            log.warn("Redis SessionGate read warning key={}: {}", redisKey(ownerHash, sessionId), e.getMessage());
            return super.activeRequest(ownerHash, sessionId);
        }
    }

    private static String redisKey(String ownerHash, String sessionId) {
        return KEY_PREFIX + (ownerHash == null ? "" : ownerHash) + ":" + (sessionId == null ? "" : sessionId);
    }
}
