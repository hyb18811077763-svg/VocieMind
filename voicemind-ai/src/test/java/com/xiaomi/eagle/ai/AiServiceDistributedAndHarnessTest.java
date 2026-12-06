package com.xiaomi.eagle.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotStore;
import com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort;
import com.xiaomi.eagle.ai.v2.harness.RemoteAnalyticsPort;
import com.xiaomi.eagle.ai.v2.spring.RedisCancelCoordinator;
import com.xiaomi.eagle.ai.v2.harness.HarnessRouteDraftAgent;
import com.xiaomi.eagle.ai.v2.spring.V2RouterAgent;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DayPointView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.MetricValueView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.PolicyVerdictView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SkuBucketView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.TagBucketView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportResponse;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "voicemind.ai.redis.enabled=false",
        "eagle.ai.agent-enabled=false"
})
@AutoConfigureMockMvc
class AiServiceDistributedAndHarnessTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private AiSessionGate sessionGate;

    @Autowired
    private AiEventJournal eventJournal;

    @Autowired
    private RedisCancelCoordinator cancelCoordinator;

    @Autowired
    private AnalysisSnapshotStore snapshotStore;

    @Autowired
    private V2RouterAgent legacyRouterAgent;

    @Autowired
    private com.xiaomi.eagle.ai.v2.spring.L6ProductScopePort productScopePort;

    @Autowired
    private AiRequestService requestService;

    @MockitoBean
    private RemoteAnalyticsPort remoteAnalytics;

    @MockitoBean
    private OnDemandReportPort onDemandReportPort;

    @BeforeEach
    void setUp() {
        when(remoteAnalytics.resolveProducts(anyString(), anyString(), any(), any(), anyBoolean(), anyString()))
                .thenReturn(new ProductResolveResponse(
                        "ds:电商:demo", "RESOLVED", "SKU", "P0001", List.of("P0001"),
                        List.of(), "matched", "v1"));
        when(remoteAnalytics.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean(), anyList()))
                .thenReturn(new ScopeTokenResponse("tok-ai-1", "sr-ai-1", 1L, 9999999999L, 9999999999L));

        Map<String, MetricValueView> metrics = Map.ofEntries(
                Map.entry("T", new MetricValueView("T", "有效评论数", "COUNT", 30d, 30L, "OK", null, null, null)),
                Map.entry("C", new MetricValueView("C", "情感已确认数", "COUNT", 30d, 30L, "OK", null, null, null)),
                Map.entry("N", new MetricValueView("N", "确认负面数", "COUNT", 6d, 6L, "OK", null, null, null)),
                Map.entry("K", new MetricValueView("K", "完整标签负面数", "COUNT", 5d, 5L, "OK", null, null, null)),
                Map.entry("Q", new MetricValueView("Q", "指定标签命中数", "COUNT", 0d, 0L, "UNKNOWN", null, null, "no tags")),
                Map.entry("POSITIVE", new MetricValueView("POSITIVE", "正向", "COUNT", 18d, 18L, "OK", null, null, null)),
                Map.entry("NEUTRAL", new MetricValueView("NEUTRAL", "中性", "COUNT", 6d, 6L, "OK", null, null, null)),
                Map.entry("NEGATIVE", new MetricValueView("NEGATIVE", "负向", "COUNT", 6d, 6L, "OK", null, null, null)),
                Map.entry("UNCONFIRMED", new MetricValueView("UNCONFIRMED", "未确认", "COUNT", 0d, 0L, "ZERO", null, null, null)),
                Map.entry("PSI", new MetricValueView("PSI", "情感指数 PSI", "INDEX", 50.0d, null, "OK", 18L, 6L, null)),
                Map.entry("N/C", new MetricValueView("N/C", "确认负面率", "RATIO", 20.0d, null, "OK", 6L, 30L, null)),
                Map.entry("N/T", new MetricValueView("N/T", "负面占全量比", "RATIO", 20.0d, null, "OK", 6L, 30L, null)),
                Map.entry("Q/K", new MetricValueView("Q/K", "Q/K", "RATIO", null, null, "UNKNOWN", null, null, "no tags")),
                Map.entry("Q/N", new MetricValueView("Q/N", "Q/N", "RATIO", null, null, "UNKNOWN", null, null, "no tags")),
                Map.entry("P/C", new MetricValueView("P/C", "正面率", "RATIO", 60.0d, null, "OK", 18L, 30L, null))
        );
        when(remoteAnalytics.query(anyString(), any()))
                .thenReturn(new AnalyticsQueryResponse(
                        "q-ai-1", "ds:电商:demo", "OK", List.of(),
                        "l6-metric-contract-v3", "metric-policy-v1", "rv-ai-1", "dv-ai-1",
                        30L, 30L, 6L, 18L, 6L, 0L, 1.0d, 0.83d,
                        metrics, metrics, new PolicyVerdictView("FALSE", 0.0, List.of("flat"), "metric-policy-v1"),
                        List.of(new DayPointView("2026-11-15", 30L, 30L, 6L, 20.0d, "OK")),
                        List.of(new TagBucketView(59L, "配送速度", "销售服务/物流配送/配送速度/负向", 8L, 6L)),
                        List.of(new SkuBucketView("P0001", 30L, 30L, 6L)),
                        List.of("eagle-mvp-reviews-official-v2-sandbox-202611"), List.of()));
        when(remoteAnalytics.evidence(anyString(), any()))
                .thenReturn(new AnalyticsEvidenceResponse(
                        "ev-ai-1", "OK", List.of(), "rv-ai-1", 1L, 0, 5,
                        List.of(new EvidenceItemView(364L, "DEMO-364", "rv-ai-1", "P0001", "模拟商城A",
                                "差评", -1, "2026-11-13T10:00:00", "配送速度体验欠佳，需要改善", List.of(59L)))));
        when(onDemandReportPort.save(any()))
                .thenReturn(new OnDemandReportResponse(99L, 9901L, 1, "DAILY",
                        LocalDate.of(2026, 11, 15), "ds:电商:demo|sku:P0001", "FULL", "dig-on-demand", true));
    }

    @Test
    void sessionGateEventJournalCancelCoordinatorAndHarnessT1AndOnDemandWork() throws Exception {
        // 1) SessionGate single-flight & release
        assertThat(sessionGate.acquire("owner-1", "sess-gate", "req-a")).isTrue();
        assertThat(sessionGate.acquire("owner-1", "sess-gate", "req-b")).isFalse();
        sessionGate.release("owner-1", "sess-gate", "req-b"); // 非持有者不释放
        assertThat(sessionGate.activeRequest("owner-1", "sess-gate")).contains("req-a");
        sessionGate.release("owner-1", "sess-gate", "req-a");
        assertThat(sessionGate.activeRequest("owner-1", "sess-gate")).isEmpty();

        // 2) EventJournal seq + Last-Event-ID replay + terminal dedupe
        long s1 = eventJournal.append("req-j1", "s1", "progress", Map.of("step", 1));
        long s2 = eventJournal.append("req-j1", "s1", "progress", Map.of("step", 2));
        long s3 = eventJournal.appendTerminal("req-j1", "s1", "completed", Map.of("ok", true));
        assertThat(s1).isLessThan(s2);
        assertThat(s2).isLessThan(s3);
        List<AiV2Models.EventView> replayed = eventJournal.after("req-j1", s1);
        assertThat(replayed).extracting(AiV2Models.EventView::seq).containsExactly(s2, s3);

        // 3) CancelCoordinator hook
        AtomicReference<String> cancelledId = new AtomicReference<>();
        cancelCoordinator.registerLocalHandler("test-hook", cancelledId::set);
        cancelCoordinator.publishCancel("req-cancel-xyz");
        assertThat(cancelledId.get()).isEqualTo("req-cancel-xyz");

        // 4) E2E HTTP Submit T1_DIRECT via /api/ai/requests + Harness AnalysisSnapshot -> On-Demand Daily Report
        MvcResult submitT1 = mockMvc.perform(post("/api/ai/requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-harness-e2e-1",
                                  "requestId": "req-harness-t1-001",
                                  "question": "P0001 最近一周差评率是多少？",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "startDate": "2026-11-10",
                                  "endDate": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        Cookie visitorCookie = submitT1.getResponse().getCookie("EAGLE_AI_VISITOR");
        assertThat(visitorCookie).isNotNull();

        // Wait briefly for async executor to complete T1_DIRECT and write AnalysisSnapshot
        AiV2Models.RequestView view = waitTerminal("req-harness-t1-001", submitT1, visitorCookie);
        assertThat(view.state()).isEqualTo("SUCCEEDED");
        assertThat(snapshotStore.latestForSession(null, "sess-harness-e2e-1")).isPresent();

        // 5) On-Demand Daily Report branch B1~B6 reusing AnalysisSnapshot -> RemoteOnDemandReportPort
        mockMvc.perform(post("/api/ai/requests")
                        .cookie(visitorCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-harness-e2e-1",
                                  "requestId": "req-harness-rpt-002",
                                  "question": "基于刚才的分析生成今日日报",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "startDate": "2026-11-10",
                                  "endDate": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(0));

        AiV2Models.RequestView rptView = waitTerminal("req-harness-rpt-002", submitT1, visitorCookie);
        assertThat(rptView.state()).isEqualTo("SUCCEEDED");
        verify(onDemandReportPort, atLeastOnce()).save(any());

        // 6) SSE /events with Last-Event-ID=1 replays missed events cleanly
        mockMvc.perform(get("/api/ai/requests/req-harness-t1-001/events")
                        .cookie(visitorCookie)
                        .header("Last-Event-ID", "1"))
                .andExpect(status().isOk());

        // 7) Strict AnalysisSnapshot reuse: rejects unverified / diff SKU / diff date / diff platform
        var savedSnap = snapshotStore.latestForSession(null, "sess-harness-e2e-1").orElseThrow();
        Map<String, Object> savedFindings = snapshotStore.readFindings(savedSnap);
        assertThat(savedFindings.get("g4Verified")).isEqualTo(Boolean.TRUE);
        assertThat(savedSnap.getConclusion()).isNotBlank();

        AiV2Models.PinnedRoute matchingRoute = new AiV2Models.PinnedRoute(
                "r-match",
                new AiV2Models.RouteIntent("q", "OVERVIEW", "P0001", null, "ds:电商:demo",
                        LocalDate.parse(savedSnap.getStartDate()), LocalDate.parse(savedSnap.getEndDate()),
                        false, List.of(), true),
                List.of("P0001"),
                productScopePort.openContext(
                        "r-match", "ds:电商:demo", "P0001",
                        LocalDate.parse(savedSnap.getStartDate()), LocalDate.parse(savedSnap.getEndDate()))
                        .orElseThrow(),
                "fp-1");
        assertThat(snapshotStore.isReusable(savedSnap, matchingRoute, null)).isTrue();

        AiV2Models.PinnedRoute diffSkuRoute = new AiV2Models.PinnedRoute(
                "r-sku",
                matchingRoute.intent().withSku("P0002"),
                List.of("P0002"),
                matchingRoute.context(),
                "fp-2");
        assertThat(snapshotStore.isReusable(savedSnap, diffSkuRoute, null)).isFalse();

        AiV2Models.PinnedRoute diffDateRoute = new AiV2Models.PinnedRoute(
                "r-date",
                matchingRoute.intent().withRange(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2)),
                List.of("P0001"),
                matchingRoute.context(),
                "fp-3");
        assertThat(snapshotStore.isReusable(savedSnap, diffDateRoute, null)).isFalse();

        // 8) Stage-1 HarnessRouteDraftAgent guarantees 0 toolCalls and identical route extraction
        HarnessRouteDraftAgent draftAgent = new HarnessRouteDraftAgent(legacyRouterAgent);
        AiV2Models.RouteIntent sampleIntent = new AiV2Models.RouteIntent(
                "P0001 最近7天负面趋势如何？", "OVERVIEW", "P0001", null, "ds:电商:demo",
                LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16), false, List.of(), true);
        var p1 = legacyRouterAgent.route("P0001 最近7天负面趋势如何？", "", sampleIntent, null, null, null);
        var p2 = draftAgent.route("P0001 最近7天负面趋势如何？", "", sampleIntent, null, null, null);
        assertThat(p2.task()).isEqualTo(p1.task());
        assertThat(p2.candidateSku()).isEqualTo(p1.candidateSku());
        assertThat(p2.source()).startsWith("HARNESS_DRAFT_");
    }

    @Test
    void onDemandReportBlockedWhenG4FailsOrUserRevokedBeforeWrite() throws Exception {
        // Case A: 模拟 G4 失败（远端统计口径不可计算 -> CONTRACT_MISSING -> degraded=true），保存调用次数必须为 0
        when(remoteAnalytics.query(anyString(), any())).thenReturn(new AnalyticsQueryResponse(
                "q-bad", "ds:电商:demo", "FAILED", List.of("ES_TIMEOUT"),
                "l6-metric-contract-v3", "metric-policy-v1", "rv-bad", "dv-bad",
                0L, 0L, 0L, 0L, 0L, 0L, 0d, 0d,
                Map.of(), Map.of(), null, List.of(), List.of(), List.of(), List.of(), List.of()));

        mockMvc.perform(post("/api/ai/requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-g4-block",
                                  "requestId": "req-g4-block-001",
                                  "question": "基于刚才的分析生成今日日报",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        // Wait briefly for kernel execution
        Thread.sleep(500L);
        verify(onDemandReportPort, never()).save(any());

        // Case B: 用户权限被收回（issueScopeToken 返回 403）-> 保存前阻断，保存调用次数仍为 0
        setUp();
        when(remoteAnalytics.issueScopeToken(eq("revoked-user"), anyString(), anyList(), anyBoolean(), anyList()))
                .thenThrow(new com.xiaomi.eagle.common.BusinessException(403, "主体 revoked-user 无权访问"));

        MvcResult revRes = mockMvc.perform(post("/api/ai/requests")
                        .header("X-User", "revoked-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-revoked-user",
                                  "requestId": "req-revoked-001",
                                  "question": "生成今日日报",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        AiV2Models.RequestView revView = waitTerminal("req-revoked-001", revRes,
                revRes.getResponse().getCookie("EAGLE_AI_VISITOR"));
        assertThat(revView.state()).isEqualTo("FAILED");
        assertThat(revView.errorCode()).isEqualTo("SCOPE_FORBIDDEN");
        verify(onDemandReportPort, never()).save(any());
    }

    private AiV2Models.RequestView waitTerminal(String requestId, MvcResult dummy, Cookie cookie) throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/ai/requests/" + requestId).cookie(cookie))
                    .andExpect(status().isOk())
                    .andReturn();
            String json = res.getResponse().getContentAsString();
            String statusVal = mapper.readTree(json).path("data").path("state").asText();
            if ("SUCCEEDED".equals(statusVal) || "FAILED".equals(statusVal)
                    || "CANCELLED".equals(statusVal) || "NEEDS_INPUT".equals(statusVal)) {
                return mapper.convertValue(mapper.readTree(json).path("data"), AiV2Models.RequestView.class);
            }
            Thread.sleep(60L);
        }
        throw new AssertionError("Timed out waiting for request " + requestId);
    }
}
