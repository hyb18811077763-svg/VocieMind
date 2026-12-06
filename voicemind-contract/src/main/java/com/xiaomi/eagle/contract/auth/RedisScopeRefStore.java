package com.xiaomi.eagle.contract.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 基于 Redis 专用键空间与 ACL 读写分离的 scopeRef 授权记录存储。
 *
 * <p>键格式：{@code vm:scope:<scopeRef>}、{@code vm:authver:<subject>}。
 * Analytics 仅持有只读凭证（scope_reader），Product/Auth 持有写凭证（scope_writer）。
 * Redis 不可用时 fail-closed 抛出 503 {@link ScopeAuthException}。
 */
public class RedisScopeRefStore {

    public static final String KEY_SCOPE_PREFIX = "vm:scope:";
    public static final String KEY_AUTH_VERSION_PREFIX = "vm:authver:";

    private final StringRedisTemplate writerTemplate;
    private final StringRedisTemplate readerTemplate;
    private final ObjectMapper mapper = new ObjectMapper();

    public RedisScopeRefStore(StringRedisTemplate writerTemplate, StringRedisTemplate readerTemplate) {
        this.writerTemplate = writerTemplate;
        this.readerTemplate = readerTemplate;
    }

    public long currentAuthVersion(String subject) {
        if (readerTemplate == null) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权范围存储未启用");
        }
        try {
            String val = readerTemplate.opsForValue().get(KEY_AUTH_VERSION_PREFIX + subject);
            if (val == null || val.isBlank()) {
                return 1L;
            }
            return Long.parseLong(val.trim());
        } catch (ScopeAuthException e) {
            throw e;
        } catch (Exception e) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权版本查询不可用", e);
        }
    }

    public long bumpAuthVersion(String subject) {
        if (writerTemplate == null) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权范围写存储未启用");
        }
        try {
            String key = KEY_AUTH_VERSION_PREFIX + subject;
            String cur = writerTemplate.opsForValue().get(key);
            long next = (cur == null || cur.isBlank()) ? 2L : Long.parseLong(cur.trim()) + 1L;
            writerTemplate.opsForValue().set(key, String.valueOf(next));
            return next;
        } catch (Exception e) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权版本推进失败", e);
        }
    }

    public void saveRecord(ScopeRefRecord record, Duration ttl) {
        if (writerTemplate == null) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权范围写存储未启用");
        }
        try {
            String json = mapper.writeValueAsString(record);
            writerTemplate.opsForValue().set(KEY_SCOPE_PREFIX + record.scopeRef(), json, ttl);
        } catch (Exception e) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "写入授权范围失败（可能内存已满或不可达）", e);
        }
    }

    public Optional<ScopeRefRecord> loadRecord(String scopeRef) {
        if (readerTemplate == null) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权范围读存储未启用");
        }
        try {
            String json = readerTemplate.opsForValue().get(KEY_SCOPE_PREFIX + scopeRef);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(mapper.readValue(json, ScopeRefRecord.class));
        } catch (Exception e) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "读取授权范围不可用", e);
        }
    }

    public ScopeRefRecord verifyTokenAndRecord(String compactToken, String secret, String expectedAudience,
                                               Instant now) {
        ScopeRefToken token = ScopeRefTokenCodec.verifyAndDecode(compactToken, secret, expectedAudience);
        Instant checkNow = now == null ? Instant.now() : now;
        if (token.expiredAt(checkNow)) {
            throw new ScopeAuthException(401, "SCOPE_TOKEN_EXPIRED", "授权凭证已过期");
        }
        long currentVersion = currentAuthVersion(token.sub());
        if (token.authVersion() < currentVersion) {
            throw new ScopeAuthException(403, "SCOPE_AUTH_REVOKED", "用户授权已更新或撤回，请重新审批范围");
        }
        ScopeRefRecord record = loadRecord(token.scopeRef())
                .orElseThrow(() -> new ScopeAuthException(403, "SCOPE_RECORD_EXPIRED", "授权范围记录不存在或已过期"));
        if (!token.sub().equals(record.subject()) || !token.datasetKey().equals(record.datasetKey())) {
            throw new ScopeAuthException(403, "SCOPE_RECORD_MISMATCH", "授权凭证与范围记录主体或数据集不一致");
        }
        if (record.authVersion() < currentVersion || checkNow.getEpochSecond() >= record.expiresAtEpochSec()) {
            throw new ScopeAuthException(403, "SCOPE_RECORD_INVALID", "授权范围记录已失效");
        }
        return record;
    }
}
