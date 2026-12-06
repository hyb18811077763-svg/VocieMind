package com.xiaomi.eagle.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotStore;
import com.xiaomi.eagle.ai.v2.harness.ExecutionBudget;
import com.xiaomi.eagle.ai.v2.harness.ExecutionMode;
import com.xiaomi.eagle.ai.v2.harness.ExpertRole;
import com.xiaomi.eagle.ai.v2.harness.G3AgentScopeMiddleware;
import com.xiaomi.eagle.ai.v2.harness.HarnessAnswerEngine;
import com.xiaomi.eagle.ai.v2.harness.HarnessRouteDraftAgent;
import com.xiaomi.eagle.ai.v2.harness.HarnessRuntimeFactory;
import com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort;
import com.xiaomi.eagle.ai.v2.harness.RemoteAnalyticsPort;
import com.xiaomi.eagle.ai.v2.harness.ResultRegistry;
import com.xiaomi.eagle.ai.v2.harness.RoutePlan;
import com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner;
import com.xiaomi.eagle.ai.v2.spring.RedisCancelCoordinator;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DayPointView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.MetricValueView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.PolicyVerdictView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SkuBucketView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.TagBucketView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ProductResolveResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest;
import com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportResponse;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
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
import java.util.Set;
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
    private HarnessRouteDraftAgent draftAgent;

    @Autowired
    private HarnessRuntimeFactory harnessRuntimeFactory;

    @Autowired
    private com.xiaomi.eagle.metrics.MetricService metricService;

    @Autowired
    private com.xiaomi.eagle.metrics.MetricPolicy metricPolicy;

    @Autowired
    private com.xiaomi.eagle.query.EvidenceService evidenceService;

    @Autowired
    private com.xiaomi.eagle.ai.v2.ConditionalTriggerGate conditionalTriggerGate;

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
        when(remoteAnalytics.readiness(anyString(), any()))
                .thenReturn(new AnalyticsReadinessResponse(
                        true, null, "ready", false, "sdv-ai-1",
                        "ds:电商:demo", "ds:电商:demo|sku:P0001",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17), 30L, 1));
        when(remoteAnalytics.query(anyString(), any()))
                .thenReturn(new AnalyticsQueryResponse(
                        "q-ai-1", "ds:电商:demo", "OK", List.of(),
                        "l6-metric-contract-v3", "metric-policy-v1", "rv-ai-1", "sdv-ai-1",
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
        when(remoteAnalytics.createSnapshot(anyString(), any()))
                .thenReturn(new DataSnapshotView(
                        "ds-ai-snap-1", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-ai-1", "rv-ai-1",
                        "dig-ai-snap-1", "sh-ai-1",
                        Map.of("T", 30), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2026-12-09T10:00:00"));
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
                                  "question": "P0001 差评率是多少？",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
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
                                  "question": "基于刚才的分析生成日报并保存",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(0));

        AiV2Models.RequestView rptView = waitTerminal("req-harness-rpt-002", submitT1, visitorCookie);
        assertThat(rptView.state()).isEqualTo("SUCCEEDED");
        ArgumentCaptor<OnDemandReportRequest> captor = ArgumentCaptor.forClass(OnDemandReportRequest.class);
        verify(onDemandReportPort, atLeastOnce()).save(captor.capture());
        OnDemandReportRequest savedReportReq = captor.getValue();
        assertThat(savedReportReq.dataSnapshotId()).isEqualTo("ds-ai-snap-1");
        assertThat(savedReportReq.dataSnapshotDigest()).isEqualTo("dig-ai-snap-1");
        assertThat(savedReportReq.dataVersion()).isEqualTo("sdv-ai-1");
        assertThat(savedReportReq.resultVersion()).isEqualTo("rv-ai-1");
        assertThat(savedReportReq.analysisSnapshotId()).isNotBlank().startsWith("snap-");
        assertThat(savedReportReq.requireAnalyticsSnapshot()).isTrue();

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
        assertThat(snapshotStore.isReusable(savedSnap, matchingRoute, "sdv-ai-1")).isTrue();
        assertThat(snapshotStore.isReusable(savedSnap, matchingRoute, "sdv-other")).isFalse();
        assertThat(snapshotStore.isReusable(savedSnap, matchingRoute, null)).isFalse();
        assertThat(snapshotStore.isReusable(savedSnap, matchingRoute, "")).isFalse();

        com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotEntity noVerSnap =
                new com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotEntity();
        noVerSnap.setId(savedSnap.getId());
        noVerSnap.setDatasetKey(savedSnap.getDatasetKey());
        noVerSnap.setSkusJson(savedSnap.getSkusJson());
        noVerSnap.setStartDate(savedSnap.getStartDate());
        noVerSnap.setEndDate(savedSnap.getEndDate());
        noVerSnap.setMetricContractVersion(savedSnap.getMetricContractVersion());
        noVerSnap.setFindingsJson(savedSnap.getFindingsJson());
        noVerSnap.setDataVersion(null);
        assertThat(snapshotStore.isReusable(noVerSnap, matchingRoute, "sdv-ai-1")).isFalse();

        AiV2Models.PinnedRoute diffSkuRoute = new AiV2Models.PinnedRoute(
                "r-sku",
                matchingRoute.intent().withSku("P0002"),
                List.of("P0002"),
                matchingRoute.context(),
                "fp-2");
        assertThat(snapshotStore.isReusable(savedSnap, diffSkuRoute, "sdv-ai-1")).isFalse();

        AiV2Models.PinnedRoute diffDateRoute = new AiV2Models.PinnedRoute(
                "r-date",
                matchingRoute.intent().withRange(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2)),
                List.of("P0001"),
                matchingRoute.context(),
                "fp-3");
        assertThat(snapshotStore.isReusable(savedSnap, diffDateRoute, "sdv-ai-1")).isFalse();

        // 8) Stage-1 HarnessRouteDraftAgent locks T1/T2/T3/clarification/on-demand behavior with 0 tool/expert calls
        Map<String, String> expectedTasks = Map.of(
                "P0001 最近一周差评率是多少？", "OVERVIEW",
                "分析 P0001 最近一周负面原因", "NEGATIVE_REASON",
                "调查 P0001 差评上升趋势原因", "TREND_THEN_REASONS",
                "帮我查一下差评原因", "NEGATIVE_REASON",
                "基于刚才的分析生成今日日报", "OVERVIEW"
        );
        for (var entry : expectedTasks.entrySet()) {
            String q = entry.getKey();
            com.xiaomi.eagle.ai.agentscope.AiRunContext stageCtx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                    "req-stage1-" + Math.abs(q.hashCode()), "owner-1", "sess-stage1",
                    System.currentTimeMillis(), 5000L, 10000L, 6, 10, e -> {}, null);
            com.xiaomi.eagle.ai.v2.AiExecutionState stageState = new com.xiaomi.eagle.ai.v2.AiExecutionState(stageCtx);
            AiV2Models.RouteIntent sampleIntent = new AiV2Models.RouteIntent(
                    q, "OVERVIEW", "P0001", null, "ds:电商:demo",
                    LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16), false, List.of(), true);
            var p2 = draftAgent.route(q, "", sampleIntent, null, stageCtx, stageState);
            assertThat(p2.task()).isEqualTo(entry.getValue());
            assertThat(p2.source()).startsWith("HARNESS_DRAFT_");
            assertThat(stageCtx.toolCalls()).isZero();
            assertThat(stageState.attempts()).isEmpty();
            assertThat(stageState.delegations()).isEmpty();
        }
    }

    @Test
    void onDemandRequiresHarnessWhenDataChangesAndBlocksPublishWhenFreezeFails() throws Exception {
        // 1) T1 写入 sdv-ai-1 快照
        MvcResult t1Res = mockMvc.perform(post("/api/ai/requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-ver-shift-1",
                                  "requestId": "req-ver-t1-001",
                                  "question": "P0001 差评率是多少？",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        Cookie cookie = t1Res.getResponse().getCookie("EAGLE_AI_VISITOR");
        assertThat(waitTerminal("req-ver-t1-001", t1Res, cookie).state()).isEqualTo("SUCCEEDED");

        // 2) 上游补数导致 dataVersion 变为 sdv-ai-2 -> 不得复用旧快照，必须重查并带新版本冻结
        when(remoteAnalytics.readiness(anyString(), any()))
                .thenReturn(new AnalyticsReadinessResponse(
                        true, null, "ready", false, "sdv-ai-2",
                        "ds:电商:demo", "ds:电商:demo|sku:P0001",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17), 35L, 1));
        AnalyticsQueryResponse baseQuery = remoteAnalytics.query("tok", null);
        when(remoteAnalytics.query(anyString(), any())).thenReturn(new AnalyticsQueryResponse(
                "q-ai-2", baseQuery.datasetKey(), baseQuery.dataStatus(), baseQuery.reasons(),
                baseQuery.metricContractVersion(), baseQuery.policyVersion(), "rv-ai-2", "sdv-ai-2",
                baseQuery.total(), baseQuery.confirmed(), baseQuery.negative(),
                baseQuery.positive(), baseQuery.neutral(), baseQuery.unconfirmed(),
                baseQuery.sentimentCoverage(), baseQuery.tagCoverage(),
                baseQuery.metrics(), baseQuery.previousMetrics(), baseQuery.riseVerdict(),
                baseQuery.trendPoints(), baseQuery.tags(), baseQuery.skus(),
                baseQuery.targetIndices(), baseQuery.missingIndices()));
        when(remoteAnalytics.createSnapshot(anyString(), any()))
                .thenReturn(new DataSnapshotView(
                        "ds-ai-snap-2", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-ai-2", "rv-ai-2",
                        "dig-ai-snap-2", "sh-ai-2",
                        Map.of("T", 30), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2026-12-09T10:00:00"));

        MvcResult odRes = mockMvc.perform(post("/api/ai/requests")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-ver-shift-1",
                                  "requestId": "req-ver-od-002",
                                  "question": "基于刚才的分析生成日报并保存",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        var blocked = waitTerminal("req-ver-od-002", odRes, cookie);
        assertThat(blocked.state()).isEqualTo("FAILED");
        assertThat(blocked.errorCode()).isEqualTo("HARNESS_MODEL_UNAVAILABLE");
        verify(onDemandReportPort, never()).save(any());

        // ③ 原版本匹配时允许复用已有快照，冻结失败仍须阻止正式发布。
        when(remoteAnalytics.readiness(anyString(), any()))
                .thenReturn(new AnalyticsReadinessResponse(
                        true, null, "ready", false, "sdv-ai-1",
                        "ds:电商:demo", "ds:电商:demo|sku:P0001",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17), 30L, 1));
        when(remoteAnalytics.createSnapshot(anyString(), any()))
                .thenThrow(new IllegalStateException("Analytics freeze timeout"));
        MvcResult freezeFailRes = mockMvc.perform(post("/api/ai/requests")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-ver-shift-1",
                                  "requestId": "req-ver-freeze-fail-003",
                                  "question": "再次生成日报并保存",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        AiV2Models.RequestView failView = waitTerminal("req-ver-freeze-fail-003", freezeFailRes, cookie);
        assertThat(failView.state()).isEqualTo("FAILED");
        assertThat(failView.errorCode()).isEqualTo("SNAPSHOT_FREEZE_FAILED");
        verify(onDemandReportPort, never()).save(any());
    }

    @Test
    void agentScopeMiddlewareAndRoutePlanEnforceExpertToolWriteAndBudget() throws Exception {
        AiV2Models.PinnedRoute pinned = new AiV2Models.PinnedRoute(
                "r-mw-1",
                new AiV2Models.RouteIntent("P0001 最近7天差评率是多少？", "OVERVIEW", "P0001", null,
                        "ds:电商:demo", LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16),
                        false, List.of(), true),
                List.of("P0001"),
                productScopePort.openContext("r-mw-1", "ds:电商:demo", "P0001",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16)).orElseThrow(),
                "fp-mw");
        com.xiaomi.eagle.ai.agentscope.AiRunContext ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "r-mw-1", "owner-1", "sess-mw-1",
                System.currentTimeMillis(), 5000L, 10000L, 3, 2, e -> {}, null);
        com.xiaomi.eagle.ai.v2.AiExecutionState state = new com.xiaomi.eagle.ai.v2.AiExecutionState(ctx);
        RoutePlan readOnlyPlan = RoutePlanPlanner.plan(pinned, new ExecutionBudget(ctx, 2, 2), false);
        assertThat(readOnlyPlan.mode()).isEqualTo(ExecutionMode.T1_DIRECT);
        assertThat(readOnlyPlan.writeAuthorized()).isFalse();

        G3AgentScopeMiddleware mw = new G3AgentScopeMiddleware(readOnlyPlan, ExpertRole.DATA_AGENT, state);
        List<?> deniedWrite = mw.onActing(null, null,
                        new ActingInput(List.of(new ToolUseBlock("c1", "save_on_demand_report", Map.of()))),
                        in -> Flux.empty())
                .collectList().block();
        assertThat(deniedWrite).hasSize(1);
        assertThat(deniedWrite.get(0)).isInstanceOf(io.agentscope.core.event.AllToolsDeniedEvent.class);

        G3AgentScopeMiddleware wrongExpert = new G3AgentScopeMiddleware(readOnlyPlan, ExpertRole.ACTION_AGENT, state);
        List<?> deniedExpert = wrongExpert.onActing(null, null,
                        new ActingInput(List.of(new ToolUseBlock("c2", "summarize_metrics", Map.of()))),
                        in -> Flux.empty())
                .collectList().block();
        assertThat(deniedExpert).hasSize(1);
        assertThat(deniedExpert.get(0)).isInstanceOf(io.agentscope.core.event.AllToolsDeniedEvent.class);

        // 扩权升级到 v2 才放行写工具
        RoutePlan upgraded = readOnlyPlan.upgradeToV2(
                Set.of(ExpertRole.ACTION_AGENT), Set.of("save_on_demand_report"), true, "TEST_UPGRADE");
        assertThat(upgraded.planVersion()).isEqualTo(2);
        G3AgentScopeMiddleware upgradedMw = new G3AgentScopeMiddleware(upgraded, ExpertRole.ACTION_AGENT, state);
        java.util.concurrent.atomic.AtomicBoolean forwarded = new java.util.concurrent.atomic.AtomicBoolean(false);
        upgradedMw.onActing(null, null,
                        new ActingInput(List.of(new ToolUseBlock("c3", "save_on_demand_report", Map.of()))),
                        in -> {
                            forwarded.set(true);
                            return Flux.empty();
                        })
                .collectList().block();
        assertThat(forwarded.get()).isTrue();

        // ③ 规划已升级也不能在取消后调用正式报告的写入端口。
        var session = new com.xiaomi.eagle.ai.v2.spring.V2ToolSession(pinned, ctx, state, mapper);
        var g3 = new com.xiaomi.eagle.ai.v2.harness.G3ToolSecurityMiddleware(
                upgraded, session, new ResultRegistry(), mapper);
        var action = new com.xiaomi.eagle.ai.v2.harness.ActionExpertToolbox(g3, onDemandReportPort);
        var command = org.mockito.Mockito.mock(OnDemandReportRequest.class);
        when(command.idempotencyKey()).thenReturn("cancelled-report");
        ctx.cancel("USER_CANCELLED");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> action.executeSave(command))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CANCELLED");
        verify(onDemandReportPort, never()).save(any());

    }

    @Test
    void agentSendRejectsUnknownLabelEvenWhenOnlyOneExpertWasSpawned() {
        var context = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "req-send", "owner", "sess-send", System.currentTimeMillis(),
                10000L, 10000L, 8, 8, event -> {}, null);
        var state = new com.xiaomi.eagle.ai.v2.AiExecutionState(context);
        var registry = new ResultRegistry();
        var plan = new RoutePlan(1, ExecutionMode.T2_SINGLE_EXPERT,
                Set.of(ExpertRole.DATA_AGENT), Set.of("get_trend"), false, false,
                null, null, "TEST_AGENT_SEND");
        var middleware = G3AgentScopeMiddleware.forHarnessController(plan, state, registry);

        middleware.onActing(null, null,
                new ActingInput(List.of(toolCall("spawn", "agent_spawn", Map.of(
                        "agent_id", "data_agent", "label", "data_agent")))),
                input -> Flux.empty()).blockLast();

        var denied = middleware.onActing(null, null,
                new ActingInput(List.of(toolCall("send-unknown", "agent_send", Map.of(
                        "label", "other-session", "message", "补充事实")))),
                input -> Flux.empty()).collectList().block();
        assertThat(denied).hasSize(1);
        assertThat(denied.get(0)).isInstanceOf(io.agentscope.core.event.AllToolsDeniedEvent.class);

        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        middleware.onActing(null, null,
                new ActingInput(List.of(toolCall("send-known", "agent_send", Map.of(
                        "label", "data_agent", "message", "补充事实")))),
                input -> {
                    accepted.set(true);
                    return Flux.empty();
                }).blockLast();
        assertThat(accepted).isTrue();
    }

    @Test
    void onDemandReportBlockedWithoutTrustedDataOrAfterUserRevocation() throws Exception {
        // ① 没有可复用的可信分析结果时，禁止调用报告保存。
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
        // ② 先在用户有权限时取得已验收快照，再撤权，验证保存前的重验。
        MvcResult permitted = mockMvc.perform(post("/api/ai/requests")
                        .header("X-User", "revoked-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-revoked-user",
                                  "requestId": "req-revoked-t1",
                                  "question": "P0001 差评率是多少？",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        assertThat(waitTerminal("req-revoked-t1", permitted,
                permitted.getResponse().getCookie("EAGLE_AI_VISITOR")).state()).isEqualTo("SUCCEEDED");
        when(remoteAnalytics.issueScopeToken(eq("revoked-user"), anyString(), anyList(), anyBoolean(), anyList()))
                .thenThrow(new com.xiaomi.eagle.common.BusinessException(403, "主体 revoked-user 无权访问"));

        MvcResult revRes = mockMvc.perform(post("/api/ai/requests")
                        .cookie(permitted.getResponse().getCookie("EAGLE_AI_VISITOR"))
                        .header("X-User", "revoked-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "sess-revoked-user",
                                  "requestId": "req-revoked-001",
                                  "question": "基于刚才的分析生成日报并保存",
                                  "datasetKey": "ds:电商:demo",
                                  "sku": "P0001",
                                  "from": "2026-11-10",
                                  "to": "2026-11-16"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();
        AiV2Models.RequestView revView = waitTerminal("req-revoked-001", revRes,
                permitted.getResponse().getCookie("EAGLE_AI_VISITOR"));
        assertThat(revView.state()).isEqualTo("FAILED");
        assertThat(revView.errorCode()).isEqualTo("SCOPE_FORBIDDEN");
        verify(onDemandReportPort, never()).save(any());
    }

    @Test
    void nativeHarnessAgentExecutesStage1DraftAndStage2SubagentDelegationsWithG3AndSharedBudget() {
        // 1) 阶段一原生 HarnessAgent：驱动真实 HarnessAgent 输出结构化草案，且尝试调用工具时被 Stage-1 拦截器拒绝（0 业务工具、0 委托）
        HarnessRuntimeFactory stage1Factory = harnessRuntimeFactory.withModelOverride(ctx -> new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                // 阶段一严禁暴露任何业务工具或子 Agent 委托工具（agent_spawn/agent_send）
                assertThat(tools).extracting(ToolSchema::getName)
                        .doesNotContain("agent_spawn", "agent_send", "summarize_metrics", "get_trend", "save_on_demand_report");
                String draftJson = """
                        {"action":"NEW_QUESTION","task":"TREND_THEN_REASONS","conditional":true,
                         "candidateSku":"P0001","days":7,"missingFields":[]}
                        """;
                return Flux.just(ChatResponse.builder()
                        .id("s1-resp-1")
                        .content(List.of(TextBlock.builder().text(draftJson).build()))
                        .usage(new ChatUsage(40, 30, 0.1))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-stage1-model";
            }
        });
        HarnessRouteDraftAgent nativeDraftAgent = new HarnessRouteDraftAgent(stage1Factory, 4000L);
        com.xiaomi.eagle.ai.agentscope.AiRunContext s1Ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "req-native-s1", "user-s1", "sess-native-s1",
                System.currentTimeMillis(), 10000L, 15000L, 6, 10, e -> {}, null);
        com.xiaomi.eagle.ai.v2.AiExecutionState s1State = new com.xiaomi.eagle.ai.v2.AiExecutionState(s1Ctx);
        AiV2Models.RouteProposal s1Proposal = nativeDraftAgent.route(
                "最近7天负面趋势，如果明显上涨再查原因", "",
                new AiV2Models.RouteIntent("q", "OVERVIEW", null, null, "ds:电商:demo",
                        null, null, false, List.of(), false),
                null, s1Ctx, s1State);
        assertThat(s1Proposal.source()).isEqualTo("HARNESS_DRAFT_LLM");
        assertThat(s1Proposal.task()).isEqualTo("TREND_THEN_REASONS");
        assertThat(s1Proposal.conditional()).isTrue();
        assertThat(s1Ctx.modelCalls()).isEqualTo(1);
        assertThat(s1Ctx.toolCalls()).isZero();
        assertThat(s1State.delegations()).isEmpty();

        // 2) 阶段二 T2_SINGLE_EXPERT：原生 HarnessAgent 经 agent_spawn 委托 data_agent，并拦截越权第 2 专家与异步脱离参数
        HarnessRuntimeFactory t2Factory = harnessRuntimeFactory.withModelOverride(ctx -> new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                String sys = messages.stream()
                        .filter(m -> m.getRole() != null && "SYSTEM".equalsIgnoreCase(m.getRole().name()))
                        .map(Msg::getTextContent)
                        .reduce("", (a, b) -> a + "\n" + b);
                boolean isController = sys.contains("阶段二原生主控智能体");
                boolean hasToolResult = messages.stream().anyMatch(m -> m.getContent() != null
                        && m.getContent().stream().anyMatch(b -> b instanceof ToolResultBlock));

                if (isController) {
                    if (!hasToolResult) {
                        // 主控同时尝试：1) 合法同步委托 data_agent；2) 越权委托 action_agent；3) 异步脱离 timeout_seconds=0
                        return Flux.just(ChatResponse.builder()
                                .id("t2-ctrl-1")
                                .content(List.of(
                                        toolCall("call-ok", "agent_spawn", Map.of(
                                                "agent_id", "data_agent",
                                                "task", "查询 P0001 最近趋势",
                                                "label", "data_agent",
                                                "timeout_seconds", 10)),
                                        toolCall("call-unauth", "agent_spawn", Map.of(
                                                "agent_id", "action_agent",
                                                "task", "越权保存报告")),
                                        toolCall("call-async", "agent_spawn", Map.of(
                                                "agent_id", "data_agent",
                                                "task", "后台跑",
                                                "timeout_seconds", 0))
                                ))
                                .usage(new ChatUsage(50, 25, 0.1))
                                .finishReason("tool_calls")
                                .build());
                    }
                    boolean followedUp = messages.stream().anyMatch(m -> m.getContent() != null
                            && m.getContent().stream().anyMatch(b -> b instanceof ToolResultBlock tr
                            && "agent_send".equals(tr.getName())));
                    if (!followedUp) {
                        return Flux.just(ChatResponse.builder()
                                .id("t2-follow-up")
                                .content(List.of(toolCall("call-send", "agent_send", Map.of(
                                        "label", "data_agent", "message", "确认已获取的趋势事实",
                                        "timeout_seconds", 10))))
                                .usage(new ChatUsage(30, 15, 0.05))
                                .finishReason("tool_calls")
                                .build());
                    }
                    boolean finalized = messages.stream().anyMatch(m -> m.getContent() != null
                            && m.getContent().stream().anyMatch(b -> b instanceof ToolResultBlock tr
                            && "finalize_answer".equals(tr.getName())));
                    if (!finalized) {
                        return Flux.just(ChatResponse.builder()
                                .id("t2-ctrl-2")
                                .content(List.of(toolCall("call-fin", "finalize_answer", Map.of(
                                        "answer", "共 30 条评论，负面 6 条（差评率 20.0%）。",
                                        "conclusion", "共 30 条评论，负面 6 条。",
                                        "status", "OK"))))
                                .usage(new ChatUsage(60, 20, 0.1))
                                .finishReason("tool_calls")
                                .build());
                    }
                    return Flux.just(ChatResponse.builder()
                            .id("t2-ctrl-3")
                            .content(List.of(TextBlock.builder().text("已完成汇总").build()))
                            .usage(new ChatUsage(20, 10, 0.05))
                            .finishReason("stop")
                            .build());
                }
                // 叶子专家 data_agent：验证没有 agent_spawn 工具（禁止递归委托），调用 get_trend 后返回引用
                assertThat(tools).extracting(ToolSchema::getName).doesNotContain("agent_spawn", "finalize_answer");
                if (!hasToolResult) {
                    return Flux.just(ChatResponse.builder()
                            .id("t2-leaf-1")
                            .content(List.of(toolCall("leaf-trend", "get_trend", Map.of("granularity", "day"))))
                            .usage(new ChatUsage(30, 15, 0.05))
                            .finishReason("tool_calls")
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("t2-leaf-2")
                        .content(List.of(TextBlock.builder().text("趋势查询完成：T=30, N=6").build()))
                        .usage(new ChatUsage(30, 15, 0.05))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-t2-harness-model";
            }
        });

        HarnessAnswerEngine t2Engine = new HarnessAnswerEngine(
                t2Factory, metricService, metricPolicy, evidenceService, conditionalTriggerGate,
                snapshotStore, onDemandReportPort, remoteAnalytics, mapper, 15000L, true, true);

        AiV2Models.PinnedRoute t2Route = new AiV2Models.PinnedRoute(
                "req-native-t2",
                new AiV2Models.RouteIntent("分析 P0001 最近7天负面趋势", "TREND", "P0001", null,
                        "ds:电商:demo", LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16),
                        false, List.of(), true),
                List.of("P0001"),
                productScopePort.openContext("req-native-t2", "ds:电商:demo", "P0001",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16)).orElseThrow(),
                "fp-t2");
        com.xiaomi.eagle.ai.agentscope.AiRunContext t2Ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "req-native-t2", "user-t2", "sess-native-t2",
                System.currentTimeMillis(), 20000L, 25000L, 10, 12, e -> {}, null);
        com.xiaomi.eagle.ai.v2.AiExecutionState t2State = new com.xiaomi.eagle.ai.v2.AiExecutionState(t2Ctx);
        RoutePlan t2Plan = RoutePlanPlanner.plan(t2Route, new ExecutionBudget(t2Ctx, 2, 3), false);
        assertThat(t2Plan.mode()).isEqualTo(ExecutionMode.T2_SINGLE_EXPERT);

        AiV2Models.EngineAnswer t2Ans = t2Engine.answer(new AiV2Models.EngineRequest(
                "req-native-t2", "user-t2", "sess-native-t2", "分析 P0001 最近7天负面趋势",
                LocalDate.of(2026, 11, 16), null, "",
                LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16), List.of(), t2Route, t2Plan),
                t2Ctx, t2State);

        assertThat(t2Ans.status()).isEqualTo("OK");
        assertThat(t2State.delegatedRoles()).containsExactly(ExpertRole.DATA_AGENT);
        // 验证同时记录了 1 次获批委托 + 2 次被 G3 拦截的非法委托（action_agent 未授权 + timeout_seconds=0 异步脱离）
        assertThat(t2State.delegations()).filteredOn(ResultRegistry.DelegationRecord::allowed)
                .extracting(ResultRegistry.DelegationRecord::action)
                .containsExactly("agent_spawn", "agent_send");
        assertThat(t2State.delegations()).filteredOn(d -> !d.allowed())
                .extracting(ResultRegistry.DelegationRecord::denyCode)
                .contains("EXPERT_NOT_AUTHORIZED", "ASYNC_DELEGATION_FORBIDDEN");
        assertThat(t2Ctx.modelCalls()).isGreaterThanOrEqualTo(4); // 主控 + 叶子子专家共用同一 GatedChatModel 预算计数
        assertThat(t2Ctx.toolCalls()).isEqualTo(1);

        // 3) 阶段二 T3_MULTI_EXPERT：原生 HarnessAgent 协同委托 data_agent + evidence_agent 两类专家汇总事实
        HarnessRuntimeFactory t3Factory = harnessRuntimeFactory.withModelOverride(ctx -> new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                String sys = messages.stream()
                        .filter(m -> m.getRole() != null && "SYSTEM".equalsIgnoreCase(m.getRole().name()))
                        .map(Msg::getTextContent)
                        .reduce("", (a, b) -> a + "\n" + b);
                List<ToolResultBlock> toolResults = messages.stream()
                        .filter(m -> m.getContent() != null)
                        .flatMap(m -> m.getContent().stream())
                        .filter(b -> b instanceof ToolResultBlock)
                        .map(b -> (ToolResultBlock) b)
                        .toList();

                if (sys.contains("阶段二原生主控智能体")) {
                    if (toolResults.isEmpty()) {
                        return Flux.just(ChatResponse.builder()
                                .id("t3-ctrl-1")
                                .content(List.of(toolCall("c-data", "agent_spawn", Map.of(
                                        "agent_id", "data_agent", "task", "查询趋势指标", "timeout_seconds", 10))))
                                .usage(new ChatUsage(40, 20, 0.05))
                                .finishReason("tool_calls")
                                .build());
                    }
                    if (toolResults.size() == 1) {
                        return Flux.just(ChatResponse.builder()
                                .id("t3-ctrl-2")
                                .content(List.of(toolCall("c-ev", "agent_spawn", Map.of(
                                        "agent_id", "evidence_agent", "task", "查询负面原因与原话", "timeout_seconds", 10))))
                                .usage(new ChatUsage(40, 20, 0.05))
                                .finishReason("tool_calls")
                                .build());
                    }
                    boolean hasFinalize = toolResults.stream().anyMatch(tr -> "finalize_answer".equals(tr.getName()));
                    if (!hasFinalize) {
                        return Flux.just(ChatResponse.builder()
                                .id("t3-ctrl-3")
                                .content(List.of(toolCall("c-fin", "finalize_answer", Map.of(
                                        "answer", "共 30 条评论，负面 6 条（差评率 20.0%），主要问题为配送速度(6条)。",
                                        "conclusion", "主要问题集中在配送速度。",
                                        "evidence_ids", "364",
                                        "status", "OK"))))
                                .usage(new ChatUsage(50, 25, 0.05))
                                .finishReason("tool_calls")
                                .build());
                    }
                    return Flux.just(ChatResponse.builder()
                            .id("t3-ctrl-4")
                            .content(List.of(TextBlock.builder().text("多专家汇总完毕").build()))
                            .usage(new ChatUsage(15, 10, 0.05))
                            .finishReason("stop")
                            .build());
                }
                if (sys.contains("data_agent")) {
                    if (toolResults.isEmpty()) {
                        return Flux.just(ChatResponse.builder()
                                .id("t3-data-1")
                                .content(List.of(toolCall("d-1", "get_trend", Map.of("granularity", "day"))))
                                .usage(new ChatUsage(25, 15, 0.05))
                                .finishReason("tool_calls")
                                .build());
                    }
                    return Flux.just(ChatResponse.builder()
                            .id("t3-data-2")
                            .content(List.of(TextBlock.builder().text("指标 T=30, N=6").build()))
                            .usage(new ChatUsage(20, 10, 0.05))
                            .finishReason("stop")
                            .build());
                }
                // evidence_agent
                if (toolResults.isEmpty()) {
                    return Flux.just(ChatResponse.builder()
                            .id("t3-ev-1")
                            .content(List.of(toolCall("e-1", "get_negative_reasons", Map.of("limit", 5))))
                            .usage(new ChatUsage(25, 15, 0.05))
                            .finishReason("tool_calls")
                            .build());
                }
                return Flux.just(ChatResponse.builder()
                        .id("t3-ev-2")
                        .content(List.of(TextBlock.builder().text("负面标签：配送速度(6条)，证据ID=364").build()))
                        .usage(new ChatUsage(20, 10, 0.05))
                        .finishReason("stop")
                        .build());
            }

            @Override
            public String getModelName() {
                return "stub-t3-harness-model";
            }
        });

        HarnessAnswerEngine t3Engine = new HarnessAnswerEngine(
                t3Factory, metricService, metricPolicy, evidenceService, conditionalTriggerGate,
                snapshotStore, onDemandReportPort, remoteAnalytics, mapper, 15000L, true, true);
        AiV2Models.PinnedRoute t3Route = new AiV2Models.PinnedRoute(
                "req-native-t3",
                new AiV2Models.RouteIntent("分析 P0001 最近7天负面趋势并排查主要差评原因", "TREND_THEN_REASONS", "P0001", null,
                        "ds:电商:demo", LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16),
                        false, List.of(), true),
                List.of("P0001"),
                t2Route.context(),
                "fp-t3");
        com.xiaomi.eagle.ai.agentscope.AiRunContext t3Ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "req-native-t3", "user-t3", "sess-native-t3",
                System.currentTimeMillis(), 20000L, 25000L, 6, 12, e -> {}, null);
        com.xiaomi.eagle.ai.v2.AiExecutionState t3State = new com.xiaomi.eagle.ai.v2.AiExecutionState(t3Ctx);
        RoutePlan t3Plan = RoutePlanPlanner.plan(t3Route, new ExecutionBudget(t3Ctx, 2, 3), false);
        assertThat(t3Plan.mode()).isEqualTo(ExecutionMode.T3_MULTI_EXPERT);

        AiV2Models.EngineAnswer t3Ans = t3Engine.answer(new AiV2Models.EngineRequest(
                "req-native-t3", "user-t3", "sess-native-t3", "分析 P0001 最近7天负面趋势并排查主要差评原因",
                LocalDate.of(2026, 11, 16), null, "",
                LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16), List.of(), t3Route, t3Plan),
                t3Ctx, t3State);

        assertThat(t3Ans.status()).isEqualTo("OK");
        assertThat(t3State.delegatedRoles()).containsExactlyInAnyOrder(ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT);
        assertThat(t3State.delegations()).filteredOn(ResultRegistry.DelegationRecord::allowed)
                .extracting(ResultRegistry.DelegationRecord::agentId)
                .containsExactly("data_agent", "evidence_agent");
        assertThat(t3State.executedTasks()).contains("TREND", "NEGATIVE_REASON");
        assertThat(t3Ans.evidenceIds()).contains("364");
        assertThat(t3Ctx.toolCalls()).isEqualTo(2);

        // ④ 无可复用快照时，按需日报通过原生主控分派补查，阶段二只生成候选命令。
        var reportContext = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "req-native-report", "user-report", "sess-native-report",
                System.currentTimeMillis(), 20000L, 25000L, 10, 12, event -> {}, null);
        var reportState = new com.xiaomi.eagle.ai.v2.AiExecutionState(reportContext);
        var reportPlan = RoutePlanPlanner.plan(t3Route, new ExecutionBudget(reportContext, 2, 3), true);
        assertThat(reportPlan.mode()).isEqualTo(ExecutionMode.T3_MULTI_EXPERT);
        assertThat(reportPlan.writeAuthorized()).isFalse();
        assertThat(reportPlan.allowsTool("save_on_demand_report")).isFalse();
        var reportAnswer = t3Engine.answer(new AiV2Models.EngineRequest(
                "req-native-report", "user-report", "sess-native-report", "生成 P0001 日报",
                LocalDate.of(2026, 11, 16), null, "",
                LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16), List.of(), t3Route, reportPlan),
                reportContext, reportState);
        assertThat(reportState.delegatedRoles()).contains(ExpertRole.DATA_AGENT, ExpertRole.EVIDENCE_AGENT);
        assertThat(reportAnswer.pendingOnDemandReport()).isNotNull();
        verify(onDemandReportPort, never()).save(any());

        // 4) 取消信号验证：请求已取消时，HarnessAgent 立即终止且不再触发任何专家委托或确定性补查
        com.xiaomi.eagle.ai.agentscope.AiRunContext cancelledCtx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "req-native-cancel", "user-c", "sess-native-c",
                System.currentTimeMillis(), 20000L, 25000L, 6, 12, e -> {}, null);
        cancelledCtx.cancel("USER_CANCEL");
        com.xiaomi.eagle.ai.v2.AiExecutionState cancelledState = new com.xiaomi.eagle.ai.v2.AiExecutionState(cancelledCtx);
        t3Engine.answer(new AiV2Models.EngineRequest(
                "req-native-cancel", "user-c", "sess-native-c", "分析 P0001 最近7天负面趋势并排查原因",
                LocalDate.of(2026, 11, 16), null, "",
                LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 16), List.of(), t3Route,
                RoutePlanPlanner.plan(t3Route, new ExecutionBudget(cancelledCtx, 2, 3), false)),
                cancelledCtx, cancelledState);
        assertThat(cancelledState.delegations()).isEmpty();
        assertThat(cancelledCtx.toolCalls()).isZero();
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

    private ToolUseBlock toolCall(String id, String name, Map<String, Object> args) {
        try {
            return new ToolUseBlock(id, name, args, mapper.writeValueAsString(args), Map.of());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
