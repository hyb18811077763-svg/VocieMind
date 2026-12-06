package com.xiaomi.eagle.query;

import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.spring.L6ProductScopePort;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.contract.api.ProductContractDtos;
import com.xiaomi.eagle.contract.auth.RedisScopeRefStore;
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import com.xiaomi.eagle.contract.auth.ScopeRefToken;
import com.xiaomi.eagle.contract.auth.ScopeRefTokenCodec;
import com.xiaomi.eagle.report.ReportAccessGuard;
import com.xiaomi.eagle.report.ReportInboxService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Product / Auth 内部边界接口（供 voicemind-analytics / voicemind-report / voicemind-ai 调用）：
 * <ul>
 *   <li>{@code /internal/v1/products/resolve}：商品主数据解析（禁止 Analytics 反向调用）；</li>
 *   <li>{@code /internal/v1/auth/scope-token}：签发短期 ScopeRefToken 并将 ScopeRefRecord 写入 Redis；</li>
 *   <li>{@code /internal/v1/auth/revoke}：推进用户授权版本实现即时吊销；</li>
 *   <li>{@code /internal/v1/auth/recipients}：按 reportScopeRef 解析合法站内信接收人。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/internal/v1")
public class InternalProductAuthController {

    private final ProductService productService;
    private final L6ProductScopePort productScopePort;
    private final ReportAccessGuard accessGuard;
    private final ReportInboxService inboxService;

    private final String scopeSecret;
    private final RedisScopeRefStore redisScopeStore;
    private final Map<String, Long> memoryAuthVersions = new ConcurrentHashMap<>();

    @Autowired
    public InternalProductAuthController(
            ProductService productService,
            L6ProductScopePort productScopePort,
            ReportAccessGuard accessGuard,
            ReportInboxService inboxService,
            @Value("${voicemind.security.scope-secret:voicemind-v21-scope-hmac-secret-20261206}") String scopeSecret,
            @Value("${voicemind.scope-redis.enabled:false}") boolean scopeRedisEnabled,
            @Value("${voicemind.scope-redis.host:127.0.0.1}") String redisHost,
            @Value("${voicemind.scope-redis.port:6379}") int redisPort,
            @Value("${voicemind.scope-redis.writer-user:scope_writer}") String writerUser,
            @Value("${voicemind.scope-redis.writer-password:scope_write_pass}") String writerPass,
            @Value("${voicemind.scope-redis.timeout-ms:1500}") long timeoutMs) {
        this.productService = productService;
        this.productScopePort = productScopePort;
        this.accessGuard = accessGuard;
        this.inboxService = inboxService;
        this.scopeSecret = scopeSecret;
        if (scopeRedisEnabled) {
            RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(redisHost, redisPort);
            cfg.setUsername(writerUser);
            cfg.setPassword(RedisPassword.of(writerPass));
            LettuceClientConfiguration clientCfg = LettuceClientConfiguration.builder()
                    .commandTimeout(Duration.ofMillis(Math.max(300L, timeoutMs)))
                    .build();
            LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg, clientCfg);
            factory.afterPropertiesSet();
            StringRedisTemplate tpl = new StringRedisTemplate(factory);
            tpl.afterPropertiesSet();
            this.redisScopeStore = new RedisScopeRefStore(tpl, tpl);
            log.info("internal auth scope-token store initialized with Redis writer user={} host={}:{}",
                    writerUser, redisHost, redisPort);
        } else {
            this.redisScopeStore = null;
        }
    }

    @Operation(summary = "内部接口：解析商品范围（SKU / SPU / 系列 / 别名 / 全盘 / 文本识别）")
    @PostMapping("/products/resolve")
    public ApiResponse<ProductContractDtos.ProductResolveResponse> resolveProduct(
            @RequestBody ProductContractDtos.ProductResolveRequest request) {
        String datasetKey = productService.requireAuthorized(request == null ? null : request.datasetKey());
        if (request != null && request.allProducts()) {
            ProductResolution all = productService.resolveAll();
            return ApiResponse.ok(toResponse(datasetKey, null, all));
        }
        if (request != null && request.value() != null && !request.value().isBlank()) {
            ProductQuery.Kind kind = request.kind() == null || request.kind().isBlank()
                    ? ProductQuery.Kind.AUTO
                    : ProductQuery.Kind.valueOf(request.kind().trim().toUpperCase());
            ProductResolution res = productService.resolve(new ProductQuery(kind, request.value().trim()));
            return ApiResponse.ok(toResponse(datasetKey, request.value().trim(), res));
        }
        if (request != null && request.question() != null && !request.question().isBlank()) {
            Optional<AiProductScopePort.Resolution> mentioned = productScopePort.resolveMentioned(request.question());
            if (mentioned.isPresent()) {
                AiProductScopePort.Resolution r = mentioned.get();
                String status = r.found() ? "RESOLVED" : (r.ambiguous() ? "AMBIGUOUS" : "NOT_FOUND");
                List<ProductContractDtos.CandidateView> cands = r.candidates().stream()
                        .map(c -> new ProductContractDtos.CandidateView(c, null, "UNKNOWN", r.kind(), r.reason()))
                        .toList();
                return ApiResponse.ok(new ProductContractDtos.ProductResolveResponse(
                        datasetKey, status, r.kind(), r.term(), r.skus(), cands, r.reason(), "v1"));
            }
        }
        return ApiResponse.ok(new ProductContractDtos.ProductResolveResponse(
                datasetKey, "NONE", "NONE", null, List.of(), List.of(), "未指定商品范围", "v1"));
    }

    @Operation(summary = "内部接口：签发短期 ScopeRefToken 并将授权记录写入 Redis")
    @PostMapping("/auth/scope-token")
    public ApiResponse<ProductContractDtos.ScopeTokenResponse> issueScopeToken(
            @RequestBody ProductContractDtos.ScopeTokenRequest request) {
        if (request == null || request.subject() == null || request.subject().isBlank()) {
            throw new BusinessException(400, "缺少主体 subject");
        }
        String subject = request.subject().trim();
        String datasetKey = productService.requireAuthorized(request.datasetKey());

        // 若主体非匿名/系统内部批处理/AI Harness/Report Worker，则校验证件/范围
        if (!"system".equalsIgnoreCase(subject) && !"admin".equalsIgnoreCase(subject)
                && !"ai-harness".equalsIgnoreCase(subject)
                && !"report-worker".equalsIgnoreCase(subject)) {
            if (request.allSkus() || request.skus() == null || request.skus().isEmpty()) {
                if (!accessGuard.canUserReadScope(subject, datasetKey)) {
                    throw new BusinessException(403, "主体 " + subject + " 无权访问全盘数据集 " + datasetKey);
                }
            } else {
                for (String sku : request.skus()) {
                    if (!accessGuard.canUserReadScope(subject, datasetKey + "|sku:" + sku)) {
                        throw new BusinessException(403, "主体 " + subject + " 无权访问 SKU " + sku);
                    }
                }
            }
        }

        Instant now = Instant.now();
        long ttlSec = request.ttlSeconds() == null
                ? 300L : Math.max(30L, Math.min(request.ttlSeconds(), 300L));
        long recordTtlSec = Math.max(600L, ttlSec * 2L);
        long expSec = now.plusSeconds(ttlSec).getEpochSecond();
        long recExpSec = now.plusSeconds(recordTtlSec).getEpochSecond();
        String scopeRef = "sr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        long authVer = redisScopeStore != null
                ? redisScopeStore.currentAuthVersion(subject)
                : memoryAuthVersions.getOrDefault(subject, 1L);

        ScopeRefRecord record = new ScopeRefRecord(
                scopeRef,
                subject,
                datasetKey,
                request.skus(),
                request.allSkus(),
                request.platforms(),
                authVer,
                now.getEpochSecond(),
                recExpSec,
                request.catalogVersion() == null ? "v1" : request.catalogVersion()
        );
        if (redisScopeStore != null) {
            redisScopeStore.saveRecord(record, Duration.ofSeconds(recordTtlSec));
        }

        String audience = request.audience() == null || request.audience().isBlank()
                ? "voicemind-analytics" : request.audience().trim();
        ScopeRefToken token = new ScopeRefToken(subject, datasetKey, audience, expSec,
                scopeRef, authVer, now.getEpochSecond());
        String compact = ScopeRefTokenCodec.encode(token, scopeSecret);

        return ApiResponse.ok(new ProductContractDtos.ScopeTokenResponse(
                compact, scopeRef, authVer, expSec, recExpSec));
    }

    @Operation(summary = "内部接口：推进主体授权版本（立即撤销既有 ScopeRefToken）")
    @PostMapping("/auth/revoke")
    public ApiResponse<Map<String, Object>> revokeSubject(@RequestBody Map<String, String> body) {
        String subject = body == null ? null : body.get("subject");
        if (subject == null || subject.isBlank()) {
            throw new BusinessException(400, "缺少 subject");
        }
        long nextVer = redisScopeStore != null
                ? redisScopeStore.bumpAuthVersion(subject.trim())
                : memoryAuthVersions.merge(subject.trim(), 2L, (oldVal, ignored) -> oldVal + 1L);
        return ApiResponse.ok(Map.of("subject", subject.trim(), "authVersion", nextVer));
    }

    @Operation(summary = "内部接口：解析报告发布事件合法接收人列表")
    @PostMapping("/auth/recipients")
    public ApiResponse<ProductContractDtos.RecipientResolveResponse> resolveRecipients(
            @RequestBody ProductContractDtos.RecipientResolveRequest request) {
        String ref = request == null ? "" : request.reportScopeRef();
        return ApiResponse.ok(new ProductContractDtos.RecipientResolveResponse(
                ref, inboxService.resolveAuthorizedUsers(ref)));
    }

    private ProductContractDtos.ProductResolveResponse toResponse(String datasetKey, String term,
                                                                  ProductResolution res) {
        String status = switch (res.status()) {
            case RESOLVED -> "RESOLVED";
            case AMBIGUOUS -> "AMBIGUOUS";
            case NOT_FOUND -> "NOT_FOUND";
        };
        List<ProductContractDtos.CandidateView> candidates = res.candidates().stream()
                .map(c -> new ProductContractDtos.CandidateView(
                        c.sku(), c.title(), c.status(), c.matchedBy(), c.reason()))
                .toList();
        return new ProductContractDtos.ProductResolveResponse(
                datasetKey,
                status,
                res.matchedBy() == null ? "NONE" : res.matchedBy().name(),
                term,
                res.skuCodes(),
                candidates,
                res.reason(),
                "v1");
    }
}
