package com.xiaomi.eagle.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SnapshotLeaseRequest;
import com.xiaomi.eagle.contract.auth.RedisScopeRefStore;
import com.xiaomi.eagle.contract.auth.ScopeAuthException;
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import com.xiaomi.eagle.contract.auth.ScopeRefToken;
import com.xiaomi.eagle.contract.auth.ScopeRefTokenCodec;
import com.xiaomi.eagle.contract.auth.ServiceAuthHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "voicemind.scope-redis.enabled=false",
        "voicemind.security.scope-secret=test-scope-secret-20261206",
        "voicemind.analytics.bulkhead.interactive-permits=4",
        "voicemind.analytics.bulkhead.batch-permits=1",
        "voicemind.analytics.bulkhead.wait-ms=120"
})
@AutoConfigureMockMvc
class AnalyticsSecurityAndSnapshotTest {

    private static final String SECRET = "test-scope-secret-20261206";
    private static final Map<String, String> REDIS_KV = new ConcurrentHashMap<>();
    private static final AtomicBoolean REDIS_DOWN = new AtomicBoolean(false);

    @TestConfiguration
    static class StubScopeStoreConfig {
        @Bean
        @Primary
        AnalyticsScopeVerifier testScopeVerifier() {
            StringRedisTemplate template = Mockito.mock(StringRedisTemplate.class);
            @SuppressWarnings("unchecked")
            ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
            when(template.opsForValue()).thenReturn(ops);
            when(ops.get(anyString())).thenAnswer(inv -> {
                if (REDIS_DOWN.get()) {
                    throw new IllegalStateException("Redis connection refused");
                }
                return REDIS_KV.get(inv.getArgument(0, String.class));
            });
            Mockito.doAnswer(inv -> {
                if (REDIS_DOWN.get()) {
                    throw new IllegalStateException("Redis connection refused");
                }
                REDIS_KV.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
                return null;
            }).when(ops).set(anyString(), anyString());
            Mockito.doAnswer(inv -> {
                if (REDIS_DOWN.get()) {
                    throw new IllegalStateException("Redis connection refused");
                }
                REDIS_KV.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
                return null;
            }).when(ops).set(anyString(), anyString(), any(Duration.class));

            RedisScopeRefStore store = new RedisScopeRefStore(template, template);
            return new AnalyticsScopeVerifier(true, SECRET, store);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private DataSnapshotService snapshotService;

    @Autowired
    private DataSnapshotRepository snapshotRepository;

    @Autowired
    private SnapshotLeaseRepository leaseRepository;

    @Autowired
    private AnalyticsBulkhead bulkhead;

    @MockitoBean
    private EsAnalyticsSearchClient esClient;

    private RedisScopeRefStore writerStore;

    @BeforeEach
    void setUp() throws Exception {
        REDIS_KV.clear();
        REDIS_DOWN.set(false);
        StringRedisTemplate writerTemplate = Mockito.mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
        when(writerTemplate.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> REDIS_KV.get(inv.getArgument(0, String.class)));
        Mockito.doAnswer(inv -> {
            REDIS_KV.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
            return null;
        }).when(ops).set(anyString(), anyString());
        Mockito.doAnswer(inv -> {
            REDIS_KV.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        writerStore = new RedisScopeRefStore(writerTemplate, writerTemplate);

        when(esClient.indexExists(anyString())).thenReturn(true);
        when(esClient.openPit(anyList(), anyString())).thenReturn(null);
        JsonNode mockEsResp = mapper.readTree("""
                {
                  "_shards": {"total": 1, "successful": 1, "failed": 0},
                  "timed_out": false,
                  "hits": {"total": {"value": 30}},
                  "aggregations": {
                    "confirmed": {"doc_count": 30},
                    "negative": {"doc_count": 6},
                    "kNeg": {"doc_count": 5},
                    "tagged": {"doc_count": 20},
                    "maxDocVersion": {"value": 1795777185181000},
                    "sentiment": {
                      "buckets": [
                        {"key": 1, "doc_count": 18},
                        {"key": 0, "doc_count": 6},
                        {"key": -1, "doc_count": 6}
                      ]
                    },
                    "byDay": {"buckets": []},
                    "tags": {"leaf": {"byId": {"buckets": []}}},
                    "bySku": {"buckets": [
                      {"key": "P0001", "doc_count": 30, "confirmed": {"doc_count": 30}, "negative": {"doc_count": 6}}
                    ]}
                  }
                }
                """);
        when(esClient.search(anyList(), any())).thenReturn(mockEsResp);
    }

    private String issueScopeToken(String user, String datasetKey, List<String> skus, long authVersion) {
        long now = Instant.now().getEpochSecond();
        String ref = "sr-" + user + "-" + authVersion + "-" + Math.abs(skus.hashCode());
        ScopeRefRecord rec = new ScopeRefRecord(ref, user, datasetKey, skus, false, List.of(),
                authVersion, now, now + 600, "v1");
        REDIS_KV.put(RedisScopeRefStore.KEY_AUTH_VERSION_PREFIX + user, String.valueOf(authVersion));
        writerStore.saveRecord(rec, Duration.ofMinutes(10));
        return ScopeRefTokenCodec.encode(new ScopeRefToken(user, datasetKey, "voicemind-analytics",
                now + 600, ref, authVersion, now), SECRET);
    }

    @Test
    void authorizedQueryReturnsMetricContractAndBlocksExceedingOrRevokedOrRedisDown() throws Exception {
        String token = issueScopeToken("alice", "ds:demo", List.of("P0001"), 1L);
        AnalyticsQueryRequest okReq = new AnalyticsQueryRequest(
                "req-1", "ds:demo", List.of("P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                "day", List.of("T", "C", "N", "N/C", "PSI"), List.of(),
                true, true, false, "INTERACTIVE");

        MvcResult qRes = mockMvc.perform(post("/internal/v1/analytics/query")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(okReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dataStatus").value("OK"))
                .andExpect(jsonPath("$.total").value(30))
                .andExpect(jsonPath("$.metrics.PSI.value").value(50.0))
                .andExpect(jsonPath("$.metrics['N/C'].value").value(20.0))
                .andReturn();
        JsonNode qJson = mapper.readTree(qRes.getResponse().getContentAsString());
        String queryDataVersion = qJson.path("dataVersion").asText();
        String queryResultVersion = qJson.path("resultVersion").asText();
        assertThat(queryDataVersion).startsWith("sdv-");
        assertThat(queryResultVersion).isNotBlank().isNotEqualTo(queryDataVersion);

        AnalyticsReadinessRequest readyReq = new AnalyticsReadinessRequest(
                "ds:demo", List.of("P0001"),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                "ds:demo|sku:P0001", List.of());
        MvcResult rRes = mockMvc.perform(post("/internal/v1/analytics/readiness")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(readyReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ready").value(true))
                .andReturn();
        String readinessDataVersion = mapper.readTree(rRes.getResponse().getContentAsString())
                .path("dataVersion").asText();
        assertThat(readinessDataVersion).isEqualTo(queryDataVersion);
        assertThat(AuthorizedEsQueryEngine.computeSourceDataVersion(
                "ds:demo", List.of("P0001"), List.of("京东"),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8), 30L, 1795777185181000L))
                .isNotEqualTo(queryDataVersion);
        assertThat(AuthorizedEsQueryEngine.computeSourceDataVersion(
                "ds:demo", List.of("P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8), 31L, 1795777185181000L))
                .isNotEqualTo(queryDataVersion);

        // 1) 越权 SKU -> 403
        AnalyticsQueryRequest forbiddenReq = new AnalyticsQueryRequest(
                "req-2", "ds:demo", List.of("P0001", "P0002"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                "day", List.of("T"), List.of(), false, false, false, "INTERACTIVE");
        mockMvc.perform(post("/internal/v1/analytics/query")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(forbiddenReq)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("SKU_SCOPE_EXCEEDED"));

        // 2) 吊销 authVersion -> 403
        writerStore.bumpAuthVersion("alice");
        mockMvc.perform(post("/internal/v1/analytics/query")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(okReq)))
                .andExpect(status().isForbidden());

        // 3) Redis 不可用 -> 503 fail-closed
        REDIS_DOWN.set(true);
        mockMvc.perform(post("/internal/v1/analytics/query")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(okReq)))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void snapshotReauthorizesNarrowerCallerAndManagesLeasesIdempotently() throws Exception {
        String wideToken = issueScopeToken("manager", "ds:demo", List.of("P0001", "P0002"), 1L);
        String narrowToken = issueScopeToken("analyst", "ds:demo", List.of("P0001"), 1L);

        DataSnapshotCreateRequest createReq = new DataSnapshotCreateRequest(
                "req-snap-1", "ds:demo", List.of("P0001", "P0002"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "dv-1", "rv-1", "STANDARD",
                Map.of("T", 100), List.of(), List.of(), List.of(), 72);

        MvcResult created = mockMvc.perform(post("/internal/v1/analytics/snapshots")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, wideToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(createReq)))
                .andExpect(status().isOk())
                .andReturn();
        String snapshotId = mapper.readTree(created.getResponse().getContentAsString()).path("snapshotId").asText();

        // 宽权限可读
        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}", snapshotId)
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, wideToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.snapshotId").value(snapshotId));

        // 窄权限读宽快照 -> 403
        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}", snapshotId)
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, narrowToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("SNAPSHOT_SCOPE_EXCEEDED"));

        // 租约幂等创建与释放
        SnapshotLeaseRequest leaseReq = new SnapshotLeaseRequest("ver-101", 30L);
        mockMvc.perform(post("/internal/v1/analytics/snapshots/{id}/leases", snapshotId)
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, wideToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(leaseReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        mockMvc.perform(post("/internal/v1/analytics/snapshots/{id}/leases", snapshotId)
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, wideToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(leaseReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(snapshotService.hasActiveLease(snapshotId)).isTrue();

        mockMvc.perform(delete("/internal/v1/analytics/snapshots/{id}/leases/{ver}", snapshotId, "ver-101")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, wideToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"));
        assertThat(snapshotService.hasActiveLease(snapshotId)).isFalse();
    }

    @Test
    void bulkheadIsolatesBatchSaturationFromInteractiveQueries() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch batchHeld = new CountDownLatch(1);
        CountDownLatch releaseBatch = new CountDownLatch(1);
        Future<String> batch1 = pool.submit(() -> bulkhead.execute("BATCH", () -> {
            batchHeld.countDown();
            try {
                releaseBatch.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "batch-ok";
        }));
        assertThat(batchHeld.await(2, TimeUnit.SECONDS)).isTrue();

        // 第二个 BATCH 应因 batch-permits=1 被快速拒绝 (429)
        assertThatThrownBy(() -> bulkhead.execute("BATCH", () -> "should-fail"))
                .isInstanceOf(ScopeAuthException.class)
                .hasMessageContaining("并发配额");

        // 但 INTERACTIVE 不受 BATCH 饱和影响
        String interactiveRes = bulkhead.execute("INTERACTIVE", () -> "interactive-ok");
        assertThat(interactiveRes).isEqualTo("interactive-ok");

        releaseBatch.countDown();
        assertThat(batch1.get(3, TimeUnit.SECONDS)).isEqualTo("batch-ok");
        pool.shutdownNow();
    }

    @Test
    void cleanupSkipsActivelyLeasedSnapshotsAndExpiredUnleasedSnapshotRejectsAcquireLease() throws Exception {
        String token = issueScopeToken("manager", "ds:demo", List.of("P0001"), 1L);
        DataSnapshotCreateRequest req1 = new DataSnapshotCreateRequest(
                "req-gc-1", "ds:demo", List.of("P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "dv-1", "rv-1", "STANDARD", Map.of("T", 10), List.of(), List.of(), List.of(), 1);
        DataSnapshotCreateRequest req2 = new DataSnapshotCreateRequest(
                "req-gc-2", "ds:demo", List.of("P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "dv-1", "rv-1", "STANDARD", Map.of("T", 20), List.of(), List.of(), List.of(), 1);

        String leasedSnapId = snapshotService.createSnapshot(req1).snapshotId();
        String unleasedSnapId = snapshotService.createSnapshot(req2).snapshotId();

        // 给 leasedSnapId 签发长期租约（安全余量 37 天）
        snapshotService.acquireLease(leasedSnapId, new SnapshotLeaseRequest("ver-gc-1", 37L));
        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}/leases/{ver}", leasedSnapId, "ver-gc-1")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // 模拟过期场景：把 unleasedSnapId 设为已过期，leasedSnapId 即使 expiresAt 被误回写也受活跃租约保护
        DataSnapshotEntity unleasedEntity = snapshotRepository.findById(unleasedSnapId).orElseThrow();
        unleasedEntity.setExpiresAt(LocalDateTime.now().minusMinutes(5));
        snapshotRepository.saveAndFlush(unleasedEntity);

        DataSnapshotEntity leasedEntity = snapshotRepository.findById(leasedSnapId).orElseThrow();
        leasedEntity.setExpiresAt(LocalDateTime.now().minusMinutes(5));
        snapshotRepository.saveAndFlush(leasedEntity);

        // 清理前向未租约但已过期快照续租 -> 应拒绝 410 SNAPSHOT_EXPIRED
        assertThatThrownBy(() -> snapshotService.acquireLease(
                unleasedSnapId, new SnapshotLeaseRequest("ver-gc-late", 30L)))
                .isInstanceOf(ScopeAuthException.class)
                .hasMessageContaining("已过期");

        int cleaned = snapshotService.cleanupExpiredSnapshots(LocalDateTime.now());
        assertThat(cleaned).isEqualTo(1);
        assertThat(snapshotRepository.findById(unleasedSnapId)).isEmpty();
        assertThat(snapshotRepository.findById(leasedSnapId)).isPresent();
    }
}
