package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.ai.v2.AiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.RouteHints;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Redis 待补参草案存储：基于 Lua 脚本实现版本递增、TTL 与一次性原子领取。
 *
 * <p>JSON 手写日期（epochMillis 字符串/数字）与字符串字段，不依赖 Jackson JavaTimeModule。
 */
public class RedisAiRouteDraftStore implements AiRouteDraftStore {

    private static final String KEY_PREFIX = "eagle:ai:v2:draft:";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Lua 原子保存：如果已有未过期草案，版本号在原版本基础上 +1，并设置 PX TTL。
     * KEYS[1] = key
     * ARGV[1] = incomingJson (version 占位为 0，由脚本替换)
     * ARGV[2] = initialVersion
     * ARGV[3] = ttlMillis
     * ARGV[4] = nowMillis
     */
    static final String SAVE_LUA = """
            local existing = redis.call('GET', KEYS[1])
            local nextVer = tonumber(ARGV[2])
            if existing then
              local ok, decoded = pcall(cjson.decode, existing)
              if ok and decoded and decoded['version'] then
                nextVer = tonumber(decoded['version']) + 1
              end
            end
            local obj = cjson.decode(ARGV[1])
            obj['version'] = nextVer
            local encoded = cjson.encode(obj)
            redis.call('SET', KEYS[1], encoded, 'PX', tonumber(ARGV[3]))
            return encoded
            """;

    /**
     * Lua 原子领取：校验存在、draftId、expiresAtMs、expectedVersion；成功则 DEL 并返回 JSON。
     * 返回格式：STATUS|JSON（STATUS = CLAIMED / MISSING / EXPIRED / VERSION_MISMATCH）
     */
    static final String CLAIM_LUA = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then
              return 'MISSING|'
            end
            local ok, obj = pcall(cjson.decode, raw)
            if not ok or not obj then
              redis.call('DEL', KEYS[1])
              return 'MISSING|'
            end
            local nowMs = tonumber(ARGV[3])
            local expMs = tonumber(obj['expiresAtMs'] or '0')
            if expMs > 0 and nowMs >= expMs then
              redis.call('DEL', KEYS[1])
              return 'EXPIRED|' .. raw
            end
            if ARGV[1] ~= '' and obj['draftId'] ~= ARGV[1] then
              return 'MISSING|' .. raw
            end
            if ARGV[2] ~= '' and tonumber(obj['version']) ~= tonumber(ARGV[2]) then
              return 'VERSION_MISMATCH|' .. raw
            end
            redis.call('DEL', KEYS[1])
            return 'CLAIMED|' .. raw
            """;

    /** 测试可替换脚本执行器，无需真实 Redis 服务端即可验证序列化与分支逻辑。 */
    public interface ScriptExecutor {
        String eval(String script, List<String> keys, String... args);

        String get(String key);

        void delete(String key);
    }

    private final ScriptExecutor executor;
    private final Duration defaultTtl;

    public RedisAiRouteDraftStore(StringRedisTemplate template, Duration defaultTtl) {
        this(new TemplateExecutor(template), defaultTtl);
    }

    public RedisAiRouteDraftStore(ScriptExecutor executor, Duration defaultTtl) {
        this.executor = executor;
        this.defaultTtl = defaultTtl == null || defaultTtl.isZero() || defaultTtl.isNegative()
                ? Duration.ofMinutes(15) : defaultTtl;
    }

    @Override
    public AiV2Models.ClarificationDraft save(AiV2Models.ClarificationDraft draft) {
        Instant now = Instant.now();
        Instant created = draft.createdAt() == null ? now : draft.createdAt();
        Instant expires = draft.expiresAt() == null ? now.plus(defaultTtl) : draft.expiresAt();
        long ttlMs = Math.max(1000L, Duration.between(now, expires).toMillis());
        long initialVer = Math.max(1L, draft.version());
        String payload = encode(draft, initialVer, created, expires);
        String savedJson = executor.eval(SAVE_LUA, List.of(key(draft.sessionId())),
                payload, String.valueOf(initialVer), String.valueOf(ttlMs), String.valueOf(now.toEpochMilli()));
        AiV2Models.ClarificationDraft parsed = decode(savedJson);
        return parsed != null ? parsed : draft;
    }

    @Override
    public Optional<AiV2Models.ClarificationDraft> peek(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String raw = executor.get(key(sessionId));
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        AiV2Models.ClarificationDraft draft = decode(raw);
        if (draft == null) {
            return Optional.empty();
        }
        Instant at = now == null ? Instant.now() : now;
        if (draft.expired(at)) {
            executor.delete(key(sessionId));
            return Optional.empty();
        }
        return Optional.of(draft);
    }

    @Override
    public AiV2Models.DraftClaim claim(String sessionId, String draftId, Long expectedVersion, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, null, false);
        }
        Instant at = now == null ? Instant.now() : now;
        String result = executor.eval(CLAIM_LUA, List.of(key(sessionId)),
                draftId == null ? "" : draftId,
                expectedVersion == null ? "" : String.valueOf(expectedVersion),
                String.valueOf(at.toEpochMilli()));
        if (result == null || result.isBlank()) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, null, false);
        }
        int sep = result.indexOf('|');
        String code = sep >= 0 ? result.substring(0, sep) : result;
        String json = sep >= 0 && sep + 1 < result.length() ? result.substring(sep + 1) : null;
        AiV2Models.ClarificationDraft draft = json == null || json.isBlank() ? null : decode(json);
        return switch (code) {
            case "CLAIMED" -> AiV2Models.DraftClaim.claimed(draft == null ? null : draft.claimedCopy(), false);
            case "EXPIRED" -> AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.EXPIRED, draft, false);
            case "VERSION_MISMATCH" ->
                    AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.VERSION_MISMATCH, draft, false);
            default -> AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, draft, false);
        };
    }

    @Override
    public void discard(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            executor.delete(key(sessionId));
        }
    }

    private String key(String sessionId) {
        return KEY_PREFIX + sessionId;
    }

    public static String encode(AiV2Models.ClarificationDraft draft, long version,
                                Instant created, Instant expires) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("draftId", draft.draftId());
        node.put("sessionId", draft.sessionId());
        node.put("version", version);
        node.put("question", draft.question());
        node.put("intentJson", RouteHints.encode(draft.intent()));
        ArrayNode missing = node.putArray("missingFields");
        if (draft.missingFields() != null) {
            draft.missingFields().forEach(missing::add);
        }
        ArrayNode candidates = node.putArray("candidates");
        if (draft.candidates() != null) {
            draft.candidates().forEach(candidates::add);
        }
        node.put("followUps", draft.followUps());
        node.put("createdAtMs", created.toEpochMilli());
        node.put("expiresAtMs", expires.toEpochMilli());
        return node.toString();
    }

    public static AiV2Models.ClarificationDraft decode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            AiV2Models.RouteIntent intent = RouteHints.decode(text(node, "intentJson"), null);
            List<String> missing = new ArrayList<>();
            node.path("missingFields").forEach(item -> missing.add(item.asText()));
            List<String> candidates = new ArrayList<>();
            node.path("candidates").forEach(item -> candidates.add(item.asText()));
            long createdMs = node.path("createdAtMs").asLong(0L);
            long expiresMs = node.path("expiresAtMs").asLong(0L);
            return new AiV2Models.ClarificationDraft(
                    text(node, "draftId"),
                    text(node, "sessionId"),
                    node.path("version").asLong(1L),
                    text(node, "question"),
                    intent,
                    missing,
                    candidates,
                    node.path("followUps").asInt(0),
                    createdMs > 0 ? Instant.ofEpochMilli(createdMs) : null,
                    expiresMs > 0 ? Instant.ofEpochMilli(expiresMs) : null);
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText(null);
    }

    private static final class TemplateExecutor implements ScriptExecutor {
        private final StringRedisTemplate template;

        private TemplateExecutor(StringRedisTemplate template) {
            this.template = template;
        }

        @Override
        public String eval(String script, List<String> keys, String... args) {
            DefaultRedisScript<String> redisScript = new DefaultRedisScript<>(script, String.class);
            return template.execute(redisScript, keys, (Object[]) args);
        }

        @Override
        public String get(String key) {
            return template.opsForValue().get(key);
        }

        @Override
        public void delete(String key) {
            template.delete(key);
        }
    }
}
