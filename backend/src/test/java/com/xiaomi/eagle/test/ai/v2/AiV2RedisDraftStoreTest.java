package com.xiaomi.eagle.test.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.DegradingRouteDraftStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.spring.RedisAiRouteDraftStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis 草案存储与降级壳测试：验证 JSON 编解码、TTL/版本/原子领取语义及故障降级 MySQL/内存。
 */
class AiV2RedisDraftStoreTest {

    @Test
    void redisStoreSupportsSavePeekClaimExpireAndVersionConflict() throws Exception {
        FakeRedisExecutor exec = new FakeRedisExecutor();
        RedisAiRouteDraftStore store = new RedisAiRouteDraftStore(exec, Duration.ofMinutes(15));
        Instant now = Instant.parse("2026-11-25T08:00:00Z");

        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                "看看这个商品", "OVERVIEW", "SKU-1", null, "demo",
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 24), false);

        AiV2Models.ClarificationDraft saved1 = store.save(new AiV2Models.ClarificationDraft(
                "d-r1", "s-r1", 1L, "看看这个商品", intent, List.of("SKU_AMBIGUOUS"),
                List.of("SKU-1", "SKU-2"), 0, now, now.plusSeconds(600)));
        assertEquals(1L, saved1.version());

        // 同会话再次保存版本递增
        AiV2Models.ClarificationDraft saved2 = store.save(new AiV2Models.ClarificationDraft(
                "d-r2", "s-r1", 1L, "看看这个商品", intent, List.of("SKU_AMBIGUOUS"),
                List.of("SKU-1", "SKU-2"), 1, now, now.plusSeconds(600)));
        assertEquals(2L, saved2.version());

        // peek 非消费读取
        Optional<AiV2Models.ClarificationDraft> peeked = store.peek("s-r1", now.plusSeconds(10));
        assertTrue(peeked.isPresent());
        assertEquals("d-r2", peeked.get().draftId());

        // 错误版本返回 VERSION_MISMATCH 且不消费
        AiV2Models.DraftClaim mismatch = store.claim("s-r1", "d-r2", 1L, now.plusSeconds(10));
        assertEquals(AiV2Models.DraftClaim.Status.VERSION_MISMATCH, mismatch.status());

        // 正确版本原子领取且一次性消费
        AiV2Models.DraftClaim claimed = store.claim("s-r1", "d-r2", 2L, now.plusSeconds(10));
        assertTrue(claimed.claimed());
        assertEquals(2, claimed.draft().followUps());
        assertEquals(AiV2Models.DraftClaim.Status.MISSING,
                store.claim("s-r1", "d-r2", 2L, now.plusSeconds(10)).status());

        // 过期返回 EXPIRED
        store.save(new AiV2Models.ClarificationDraft(
                "d-r3", "s-r2", 1L, "看看", intent, List.of("SKU"),
                List.of("SKU-1"), 0, now, now.plusSeconds(30)));
        AiV2Models.DraftClaim expired = store.claim("s-r2", "d-r3", 1L, now.plusSeconds(60));
        assertEquals(AiV2Models.DraftClaim.Status.EXPIRED, expired.status());
        assertFalse(store.peek("s-r2", now.plusSeconds(60)).isPresent());
    }

    @Test
    void degradingStoreFallsBackWhenRedisThrows() {
        RedisAiRouteDraftStore broken = new RedisAiRouteDraftStore(new RedisAiRouteDraftStore.ScriptExecutor() {
            @Override
            public String eval(String script, List<String> keys, String... args) {
                throw new IllegalStateException("redis connection refused");
            }

            @Override
            public String get(String key) {
                throw new IllegalStateException("redis connection refused");
            }

            @Override
            public void delete(String key) {
                throw new IllegalStateException("redis connection refused");
            }
        }, Duration.ofMinutes(15));
        InMemoryAiRouteDraftStore fallback = new InMemoryAiRouteDraftStore();
        DegradingRouteDraftStore store = new DegradingRouteDraftStore(broken, fallback);

        Instant now = Instant.now();
        AiV2Models.ClarificationDraft draft = new AiV2Models.ClarificationDraft(
                "d-fb", "s-fb", 1L, "查商品",
                new AiV2Models.RouteIntent("查商品", "OVERVIEW", "SKU-1", null, "demo", null, null, false),
                List.of("SKU"), List.of("SKU-1"), 0, now, now.plusSeconds(300));
        AiV2Models.ClarificationDraft saved = store.save(draft);
        assertTrue(store.peek("s-fb", now).isPresent());
        AiV2Models.DraftClaim claim = store.claim("s-fb", saved.draftId(), saved.version(), now);
        assertTrue(claim.claimed());
        assertTrue(claim.degraded());
    }

    /** 精确模拟 SAVE_LUA 与 CLAIM_LUA 行为的纯内存脚本执行器。 */
    private static final class FakeRedisExecutor implements RedisAiRouteDraftStore.ScriptExecutor {
        private static final ObjectMapper MAPPER = new ObjectMapper();
        private final Map<String, String> kv = new HashMap<>();

        @Override
        public String eval(String script, List<String> keys, String... args) {
            String key = keys.get(0);
            try {
                if (script.contains("redis.call('SET'")) {
                    String existing = kv.get(key);
                    long nextVer = Long.parseLong(args[1]);
                    if (existing != null) {
                        nextVer = MAPPER.readTree(existing).path("version").asLong(0L) + 1;
                    }
                    ObjectNode obj = (ObjectNode) MAPPER.readTree(args[0]);
                    obj.put("version", nextVer);
                    String encoded = MAPPER.writeValueAsString(obj);
                    kv.put(key, encoded);
                    return encoded;
                }
                String raw = kv.get(key);
                if (raw == null) {
                    return "MISSING|";
                }
                var obj = MAPPER.readTree(raw);
                long nowMs = Long.parseLong(args[2]);
                long expMs = obj.path("expiresAtMs").asLong(0L);
                if (expMs > 0 && nowMs >= expMs) {
                    kv.remove(key);
                    return "EXPIRED|" + raw;
                }
                if (!args[0].isEmpty() && !args[0].equals(obj.path("draftId").asText())) {
                    return "MISSING|" + raw;
                }
                if (!args[1].isEmpty() && obj.path("version").asLong() != Long.parseLong(args[1])) {
                    return "VERSION_MISMATCH|" + raw;
                }
                kv.remove(key);
                return "CLAIMED|" + raw;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public String get(String key) {
            return kv.get(key);
        }

        @Override
        public void delete(String key) {
            kv.remove(key);
        }
    }
}
