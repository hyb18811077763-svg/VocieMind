package com.xiaomi.eagle.analytics;

import com.xiaomi.eagle.contract.auth.RedisScopeRefStore;
import com.xiaomi.eagle.contract.auth.ScopeAuthException;
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Analytics 入口 ScopeRefToken 校验器：使用只读 Redis ACL（scope_reader），
 * 严禁反向调用 Product 或后端业务库；Redis 不可用时 fail-closed 返回 503。
 */
@Slf4j
@Component
public class AnalyticsScopeVerifier {

    private final boolean requireScopeToken;
    private final String scopeSecret;
    private final RedisScopeRefStore store;

    @Autowired
    public AnalyticsScopeVerifier(
            @Value("${voicemind.security.require-scope-token:true}") boolean requireScopeToken,
            @Value("${voicemind.security.scope-secret:voicemind-v21-scope-hmac-secret-20261206}") String scopeSecret,
            @Value("${voicemind.scope-redis.enabled:true}") boolean redisEnabled,
            @Value("${voicemind.scope-redis.host:127.0.0.1}") String redisHost,
            @Value("${voicemind.scope-redis.port:6379}") int redisPort,
            @Value("${voicemind.scope-redis.reader-user:scope_reader}") String readerUser,
            @Value("${voicemind.scope-redis.reader-password:scope_read_pass}") String readerPass,
            @Value("${voicemind.scope-redis.timeout-ms:1500}") long timeoutMs) {
        this(requireScopeToken, scopeSecret, redisEnabled
                ? buildReaderStore(redisHost, redisPort, readerUser, readerPass, timeoutMs) : null);
    }

    public AnalyticsScopeVerifier(boolean requireScopeToken, String scopeSecret, RedisScopeRefStore store) {
        this.requireScopeToken = requireScopeToken;
        this.scopeSecret = scopeSecret;
        this.store = store;
    }

    private static RedisScopeRefStore buildReaderStore(String host, int port, String user,
                                                       String pass, long timeoutMs) {
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        if (user != null && !user.isBlank()) {
            cfg.setUsername(user);
        }
        if (pass != null && !pass.isBlank()) {
            cfg.setPassword(RedisPassword.of(pass));
        }
        LettuceClientConfiguration clientCfg = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(Math.max(300L, timeoutMs)))
                .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg, clientCfg);
        factory.afterPropertiesSet();
        StringRedisTemplate readerTemplate = new StringRedisTemplate(factory);
        readerTemplate.afterPropertiesSet();
        return new RedisScopeRefStore(null, readerTemplate);
    }

    public ScopeRefRecord verify(String compactToken, String datasetKey, List<String> requestedSkus) {
        if (!requireScopeToken && (compactToken == null || compactToken.isBlank())) {
            return null;
        }
        if (store == null) {
            throw new ScopeAuthException(503, "SCOPE_STORE_UNAVAILABLE", "授权范围读存储未就绪");
        }
        ScopeRefRecord record = store.verifyTokenAndRecord(
                compactToken, scopeSecret, "voicemind-analytics", Instant.now());
        if (datasetKey != null && !datasetKey.isBlank() && !datasetKey.equals(record.datasetKey())) {
            throw new ScopeAuthException(403, "DATASET_SCOPE_MISMATCH",
                    "请求数据集 " + datasetKey + " 超出授权数据集 " + record.datasetKey());
        }
        if (requestedSkus != null && !requestedSkus.isEmpty() && !record.allowsSkus(requestedSkus)) {
            throw new ScopeAuthException(403, "SKU_SCOPE_EXCEEDED", "请求商品超出 scopeRef 授权范围");
        }
        return record;
    }
}
