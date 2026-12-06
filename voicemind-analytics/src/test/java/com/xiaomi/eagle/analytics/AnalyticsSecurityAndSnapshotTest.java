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
        return issueScopeToken(user, datasetKey, skus, false, List.of(), authVersion);
    }

    private String issueScopeToken(String user, String datasetKey, List<String> skus,
                                   boolean allSkus, List<String> platforms, long authVersion) {
        long now = Instant.now().getEpochSecond();
        String ref = "sr-" + user + "-" + authVersion + "-" + Math.abs((skus + "|" + allSkus + "|" + platforms).hashCode());
        ScopeRefRecord rec = new ScopeRefRecord(ref, user, datasetKey, skus, allSkus, platforms,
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

    @Test
    void inPlaceContentMutationAdvancesDataVersionEvenWhenCountAndMaxDocVersionUnchanged() throws Exception {
        String token = issueScopeToken("alice", "ds:demo", List.of("P0001"), 1L);
        JsonNode beforeMutation = mapper.readTree("""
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
                    "sumDocVersion": {"value": 53873315555400000},
                    "maxSeqNo": {"value": 120},
                    "sumSeqNo": {"value": 1830},
                    "sentiment": {"buckets": [{"key": 1, "doc_count": 18}, {"key": 0, "doc_count": 6}, {"key": -1, "doc_count": 6}]},
                    "byDay": {"buckets": []},
                    "tags": {"leaf": {"byId": {"buckets": []}}},
                    "bySku": {"buckets": [{"key": "P0001", "doc_count": 30, "confirmed": {"doc_count": 30}, "negative": {"doc_count": 6}}]}
                  }
                }
                """);
        // 原位重跑/回填：文档数仍是 30、最大 docVersion 仍是 1795777185181000，但某条历史文档内容与情感被原位修正，ES _seq_no 推进
        JsonNode afterInPlaceMutation = mapper.readTree("""
                {
                  "_shards": {"total": 1, "successful": 1, "failed": 0},
                  "timed_out": false,
                  "hits": {"total": {"value": 30}},
                  "aggregations": {
                    "confirmed": {"doc_count": 30},
                    "negative": {"doc_count": 7},
                    "kNeg": {"doc_count": 6},
                    "tagged": {"doc_count": 20},
                    "maxDocVersion": {"value": 1795777185181000},
                    "sumDocVersion": {"value": 53873315555400000},
                    "maxSeqNo": {"value": 121},
                    "sumSeqNo": {"value": 1895},
                    "sentiment": {"buckets": [{"key": 1, "doc_count": 17}, {"key": 0, "doc_count": 6}, {"key": -1, "doc_count": 7}]},
                    "byDay": {"buckets": []},
                    "tags": {"leaf": {"byId": {"buckets": []}}},
                    "bySku": {"buckets": [{"key": "P0001", "doc_count": 30, "confirmed": {"doc_count": 30}, "negative": {"doc_count": 7}}]}
                  }
                }
                """);

        AnalyticsQueryRequest qReq = new AnalyticsQueryRequest(
                "req-inplace-1", "ds:demo", List.of("P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                "day", List.of("T", "C", "N", "N/C"), List.of(),
                false, false, false, "INTERACTIVE");
        AnalyticsReadinessRequest rReq = new AnalyticsReadinessRequest(
                "ds:demo", List.of("P0001"),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                "ds:demo|sku:P0001", List.of());

        when(esClient.search(anyList(), any())).thenReturn(beforeMutation);
        String dvQueryBefore = mapper.readTree(mockMvc.perform(post("/internal/v1/analytics/query")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(qReq)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("dataVersion").asText();
        String dvReadyBefore = mapper.readTree(mockMvc.perform(post("/internal/v1/analytics/readiness")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(rReq)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("dataVersion").asText();
        assertThat(dvQueryBefore).isEqualTo(dvReadyBefore);

        when(esClient.search(anyList(), any())).thenReturn(afterInPlaceMutation);
        String dvQueryAfter = mapper.readTree(mockMvc.perform(post("/internal/v1/analytics/query")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(qReq)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("dataVersion").asText();
        String dvReadyAfter = mapper.readTree(mockMvc.perform(post("/internal/v1/analytics/readiness")
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(rReq)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("dataVersion").asText();

        assertThat(dvQueryAfter).isEqualTo(dvReadyAfter);
        assertThat(dvQueryAfter).isNotEqualTo(dvQueryBefore);

        // ② 别名切到新物理索引，文档数与所有全局统计保持不变。
        var oldIndex = (com.fasterxml.jackson.databind.node.ObjectNode) afterInPlaceMutation.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) oldIndex.path("aggregations"))
                .putObject("sourceIndices").putArray("buckets")
                .addObject().put("key", "reviews-generation-1").put("doc_count", 30);
        var newIndex = (com.fasterxml.jackson.databind.node.ObjectNode) oldIndex.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) newIndex.at("/aggregations/sourceIndices/buckets/0"))
                .put("key", "reviews-generation-2");
        when(esClient.search(anyList(), any())).thenReturn(oldIndex, newIndex, newIndex);
        String[] cutoverVersions = new String[3];
        for (int i = 0; i < cutoverVersions.length; i++) {
            boolean readiness = i == 2;
            var response = mockMvc.perform(post(readiness ? "/internal/v1/analytics/readiness" : "/internal/v1/analytics/query")
                            .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(readiness ? rReq : qReq)))
                    .andExpect(status().isOk()).andReturn();
            cutoverVersions[i] = mapper.readTree(response.getResponse().getContentAsString()).path("dataVersion").asText();
        }
        assertThat(cutoverVersions[1]).isNotEqualTo(cutoverVersions[0]).isEqualTo(cutoverVersions[2]);

    }

    @Test
    void multiSkuAllProductsAndEmptyPlatformSnapshotContractsAreExplicitAndConsistent() throws Exception {
        String allScopeToken = issueScopeToken("director", "ds:demo", List.of(), true, List.of(), 1L);
        String multiSkuToken = issueScopeToken("pm", "ds:demo", List.of("P0001", "P0002"), false, List.of(), 1L);
        String jdOnlyToken = issueScopeToken("jdOps", "ds:demo", List.of("P0001", "P0002"), false, List.of("京东"), 1L);

        // 1) 多 SKU 乱序写入快照，scopeHash 与归一化 skus 必须完全一致
        var multiA = snapshotService.createSnapshot(new DataSnapshotCreateRequest(
                "req-m1", "ds:demo", List.of("P0002", "P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "sdv-m", "rv-m", "STANDARD", Map.of("T", 50), List.of(), List.of(), List.of(), 72));
        var multiB = snapshotService.createSnapshot(new DataSnapshotCreateRequest(
                "req-m2", "ds:demo", List.of("P0001", "P0002", "P0001"), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "sdv-m", "rv-m", "STANDARD", Map.of("T", 50), List.of(), List.of(), List.of(), 72));
        assertThat(multiA.skus()).containsExactly("P0001", "P0002");
        assertThat(multiA.platforms()).isEmpty();
        assertThat(multiA.scopeHash()).isEqualTo(multiB.scopeHash());

        // 2) 全盘快照（skus=[]）：只有 allSkus=true 的全盘 token 可读，多 SKU 子集 token 读全盘快照 -> 403
        var allProductsSnap = snapshotService.createSnapshot(new DataSnapshotCreateRequest(
                "req-all", "ds:demo", List.of(), List.of(),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "sdv-all", "rv-all", "STANDARD", Map.of("T", 120), List.of(), List.of(), List.of(), 72));
        assertThat(allProductsSnap.scopeHash()).isNotEqualTo(multiA.scopeHash());

        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}", allProductsSnap.snapshotId())
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, allScopeToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}", allProductsSnap.snapshotId())
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, multiSkuToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("SNAPSHOT_SCOPE_EXCEEDED"));

        // 3) 空平台筛选（platforms=[]，表示全平台范围） vs 单平台筛选（platforms=["京东"]）
        var jdFilteredSnap = snapshotService.createSnapshot(new DataSnapshotCreateRequest(
                "req-jd", "ds:demo", List.of("P0001", "P0002"), List.of("京东"),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 8),
                AuthorizedEsQueryEngine.METRIC_CONTRACT_VERSION, "metric-policy-v1",
                "sdv-jd", "rv-jd", "STANDARD", Map.of("T", 25), List.of(), List.of(), List.of(), 72));
        assertThat(jdFilteredSnap.scopeHash()).isNotEqualTo(multiA.scopeHash());

        // 仅授权京东平台的调用方可读取京东快照，但读取不限平台的全平台快照（multiA, platforms=[]）必须 403！
        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}", jdFilteredSnap.snapshotId())
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, jdOnlyToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/internal/v1/analytics/snapshots/{id}", multiA.snapshotId())
                        .header(ServiceAuthHeaders.HEADER_SCOPE_TOKEN, jdOnlyToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("SNAPSHOT_PLATFORM_EXCEEDED"));
    }
}
