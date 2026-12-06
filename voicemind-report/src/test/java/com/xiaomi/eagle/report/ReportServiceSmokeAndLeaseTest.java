package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.MetricValueView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.PolicyVerdictView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SnapshotLeaseResponse;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos.OnDemandReportRequest;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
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
        "eagle.report.weekly-scheduler-enabled=false",
        "eagle.report.worker-enabled=false",
        "eagle.report.outbox.enabled=false",
        "eagle.report.inbox-consumer.enabled=false",
        "eagle.report.pdf.worker-enabled=false",
        "eagle.report.access.users=alice,analyst",
        "eagle.report.access.allowed-scope-keys=ds:电商:demo",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
@AutoConfigureMockMvc
class ReportServiceSmokeAndLeaseTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private ReportOutboxRepository outboxRepository;

    @Autowired
    private ReportJobService jobService;

    @Autowired
    private ReportJobRepository jobRepository;

    @Autowired
    private ReportVersionRepository versionRepository;

    @Autowired
    private ReportProperties reportProperties;

    @Autowired
    private ReportWorker reportWorker;

    @Autowired
    private ReportXxlJobHandlers xxlJobHandlers;

    @MockitoBean
    private ProductAuthRemoteClient authClient;

    @MockitoBean
    private AnalyticsRemoteClient analyticsClient;

    @MockitoBean
    private RabbitTemplate rabbitTemplate;

    @Test
    void onDemandReportWritesVersionAndOutboxAndDeduplicates() throws Exception {
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean()))
                .thenReturn(new ScopeTokenResponse("tok-ondemand-1", "sr-od-1", 1L, 9999999999L, 9999999999L));
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean(), anyList()))
                .thenReturn(new ScopeTokenResponse("tok-ondemand-1", "sr-od-1", 1L, 9999999999L, 9999999999L));
        when(analyticsClient.getSnapshot(eq("tok-ondemand-1"), eq("ds-123")))
                .thenReturn(new DataSnapshotView(
                        "ds-123", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 16),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-123", "rv-123",
                        "dig-123", "sh-123", Map.of("T", 30), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2027-01-12T10:00:00"));
        when(analyticsClient.acquireLeaseConfirmed(eq("tok-ondemand-1"), eq("ds-123"), anyString(), anyLong(), anyLong()))
                .thenReturn(new SnapshotLeaseResponse("ds-123", "v1", "ACTIVE",
                        LocalDateTime.now().plusDays(37).toString()));

        OnDemandReportRequest req = new OnDemandReportRequest(
                "ondemand-idem-20261206-1",
                "sess-1",
                "req-1",
                "analyst",
                "DAILY",
                LocalDate.of(2026, 11, 15),
                "ds:电商:demo|sku:P0001",
                "ds:电商:demo",
                "P0001",
                "ds-123",
                "dig-123",
                "P0001 口径日报标题",
                "有效评论 30 条，负面 6 条。",
                "负面率 20.00%。",
                Map.of("T", 30, "C", 30, "N", 6),
                List.of(),
                List.of("物流配送偏慢"),
                List.of(),
                List.of("优化配送SLA"),
                List.of("PASS"),
                "snap-ai-1",
                "sdv-123",
                "rv-123",
                "l6-metric-contract-v3",
                LocalDate.of(2026, 11, 15),
                LocalDate.of(2026, 11, 15),
                List.of(),
                Boolean.TRUE
        );

        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.created").value(true));

        // 幂等重复调用 -> created=false
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.created").value(false));

        assertThat(outboxRepository.findAll()).isNotEmpty();
    }

    @Test
    void weeklyCatchUpRejectsCallerWithoutAdminWriteAuthority() throws Exception {
        mockMvc.perform(post("/api/ai/report-jobs/weekly/catch-up").header("X-User", "analyst"))
                .andExpect(status().isForbidden());
    }

    @Test
    void onDemandEnforcesSnapshotDigestScopeAndPublishesIdempotentlyAfterRecovery() throws Exception {
        long outboxBefore = outboxRepository.count();
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean(), anyList()))
                .thenReturn(new ScopeTokenResponse("tok-enforce", "sr-enf", 1L, 9999999999L, 9999999999L));

        // 1) 缺少 ds-* 快照 ID -> 拒绝，0 Outbox
        OnDemandReportRequest missingSnap = new OnDemandReportRequest(
                "idem-missing-snap", "sess-e", "req-e1", "analyst", "DAILY", LocalDate.of(2026, 11, 15),
                "ds:电商:demo|sku:P0001", "ds:电商:demo", "P0001", null, "dig-x",
                "标题", "事实", "结论", Map.of("T", 30), List.of(), List.of(), List.of(), List.of(), List.of());
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(missingSnap)))
                .andExpect(status().is4xxClientError());
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);

        // ② 调用方不能通过兼容标记跳过新报告的快照要求。
        var bypass = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(missingSnap);
        bypass.put("requireAnalyticsSnapshot", false);
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(bypass)))
                .andExpect(status().isBadRequest());
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);

        // 2) 摘要不一致 -> 409 拒绝，0 Outbox
        when(analyticsClient.getSnapshot(eq("tok-enforce"), eq("ds-enf-1")))
                .thenReturn(new DataSnapshotView(
                        "ds-enf-1", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 16),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-enf-1", "rv-enf-1",
                        "dig-real", "sh-enf", Map.of("T", 30), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2027-01-12T10:00:00"));
        OnDemandReportRequest badDigest = new OnDemandReportRequest(
                "idem-bad-digest", "sess-e", "req-e2", "analyst", "DAILY", LocalDate.of(2026, 11, 15),
                "ds:电商:demo|sku:P0001", "ds:电商:demo", "P0001", "ds-enf-1", "dig-forged",
                "标题", "事实", "结论", Map.of("T", 30), List.of(), List.of(), List.of(), List.of(), List.of(),
                "snap-ai-2", "sdv-enf-1", "rv-enf-1", "l6-metric-contract-v3",
                LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 15), List.of(), Boolean.TRUE);
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(badDigest)))
                .andExpect(status().is4xxClientError());
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);

        // 3) 首次租约确认超时失败 -> 0 PUBLISHED、0 Outbox；同键恢复重试 -> 仅 1 个 PUBLISHED + 1 个 Outbox
        when(analyticsClient.getSnapshot(eq("tok-enforce"), eq("ds-rec-1")))
                .thenReturn(new DataSnapshotView(
                        "ds-rec-1", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 16),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-rec-1", "rv-rec-1",
                        "dig-rec-1", "sh-rec", Map.of("T", 30), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2027-01-12T10:00:00"));
        when(analyticsClient.acquireLeaseConfirmed(eq("tok-enforce"), eq("ds-rec-1"), anyString(), anyLong(), anyLong()))
                .thenThrow(new SnapshotLeaseUnavailableException("ds-rec-1", "v-rec", "租约超时"))
                .thenReturn(new SnapshotLeaseResponse("ds-rec-1", "v-rec", "ACTIVE",
                        LocalDateTime.now().plusDays(37).toString()));

        OnDemandReportRequest recoverReq = new OnDemandReportRequest(
                "idem-recover-20261206", "sess-rec", "req-rec", "analyst", "DAILY", LocalDate.of(2026, 11, 15),
                "ds:电商:demo|sku:P0001", "ds:电商:demo", "P0001", "ds-rec-1", "dig-rec-1",
                "恢复标题", "事实", "结论", Map.of("T", 30), List.of(), List.of(), List.of(), List.of(), List.of(),
                "snap-ai-rec", "sdv-rec-1", "rv-rec-1", "l6-metric-contract-v3",
                LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 15), List.of(), Boolean.TRUE);
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(recoverReq)))
                .andExpect(status().is5xxServerError());
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);

        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(recoverReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(true));
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(recoverReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(false));
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore + 1);
    }

    @Test
    void reportJobPipelineAcquiresAndReleasesDataSnapshotLeaseAcrossVersions() {
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean()))
                .thenReturn(new ScopeTokenResponse("tok-lease", "sr-1", 1L, 9999999999L, 9999999999L));

        when(analyticsClient.readiness(eq("tok-lease"), any()))
                .thenReturn(new AnalyticsReadinessResponse(true, null, "ready", false, "dv-lease-1",
                        "ds:电商:demo", "ds:电商:demo|sku:P0001",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17), 30L, 1));

        Map<String, MetricValueView> metrics = Map.ofEntries(
                Map.entry("T", new MetricValueView("T", "有效评论数", "COUNT", 30d, 30L, "OK", null, null, null)),
                Map.entry("C", new MetricValueView("C", "情感已确认数", "COUNT", 30d, 30L, "OK", null, null, null)),
                Map.entry("N", new MetricValueView("N", "确认负面数", "COUNT", 6d, 6L, "OK", null, null, null)),
                Map.entry("K", new MetricValueView("K", "完整标签负面数", "COUNT", 5d, 5L, "OK", null, null, null)),
                Map.entry("POSITIVE", new MetricValueView("POSITIVE", "正向", "COUNT", 18d, 18L, "OK", null, null, null)),
                Map.entry("NEUTRAL", new MetricValueView("NEUTRAL", "中性", "COUNT", 6d, 6L, "OK", null, null, null)),
                Map.entry("NEGATIVE", new MetricValueView("NEGATIVE", "负向", "COUNT", 6d, 6L, "OK", null, null, null)),
                Map.entry("UNCONFIRMED", new MetricValueView("UNCONFIRMED", "未确认", "COUNT", 0d, 0L, "ZERO", null, null, null)),
                Map.entry("PSI", new MetricValueView("PSI", "PSI", "INDEX", 40.0d, null, "OK", 18L, 6L, null)),
                Map.entry("N/C", new MetricValueView("N/C", "N/C", "RATIO", 20.0d, null, "OK", 6L, 30L, null)),
                Map.entry("N/T", new MetricValueView("N/T", "N/T", "RATIO", 20.0d, null, "OK", 6L, 30L, null)),
                Map.entry("P/C", new MetricValueView("P/C", "P/C", "RATIO", 60.0d, null, "OK", 18L, 30L, null))
        );
        when(analyticsClient.query(eq("tok-lease"), any()))
                .thenReturn(new AnalyticsQueryResponse(
                        "q-1", "ds:电商:demo", "OK", List.of(),
                        "l6-metric-contract-v3", "metric-policy-v1", "rv-1", "dv-lease-1",
                        30L, 30L, 6L, 18L, 6L, 0L, 1.0d, 0.83d,
                        metrics, metrics, new PolicyVerdictView("FALSE", 0.0, List.of("flat"), "metric-policy-v1"),
                        List.of(), List.of(), List.of(), List.of("idx-1"), List.of()));
        when(analyticsClient.evidence(eq("tok-lease"), any()))
                .thenReturn(new AnalyticsEvidenceResponse(
                        "ev-1", "OK", List.of(), "rv-1", 1L, 0, 20,
                        List.of(new EvidenceItemView(501L, "k501", "rv-1", "P0001", "京东",
                                "差评", -1, "2026-11-15T10:00:00", "包装略简陋", List.of(40L)))));
        when(analyticsClient.createSnapshot(eq("tok-lease"), any()))
                .thenReturn(new DataSnapshotView("ds-frozen-1", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17),
                        "l6-metric-contract-v3", "metric-policy-v1", "dv-lease-1", "rv-1",
                        "dig", "sh", Map.of(), List.of(), List.of(), List.of(), "now", "later"));
        when(analyticsClient.acquireLeaseConfirmed(eq("tok-lease"), anyString(), anyString(), anyLong(), anyLong()))
                .thenReturn(new SnapshotLeaseResponse("ds-frozen-1", "v1", "ACTIVE",
                        LocalDateTime.now().plusDays(37).toString()));
        when(analyticsClient.releaseLease(eq("tok-lease"), anyString(), anyString()))
                .thenReturn(new SnapshotLeaseResponse("ds-frozen-1", "v1", "RELEASED",
                        LocalDateTime.now().plusDays(37).toString()));

        ReportModels.ProgressView p1 = jobService.submit("WEEKLY", LocalDate.of(2026, 11, 15),
                "P0001", false, "ds:电商:demo|sku:P0001");
        assertThat(jobService.runOne(p1.getJobId())).isTrue();
        verify(analyticsClient, atLeastOnce()).acquireLeaseConfirmed(
                eq("tok-lease"), eq("ds-frozen-1"), anyString(), eq(30L), eq(7L));

        // 刷新生成第二版本 -> 应先续新租约并释放旧版本租约
        ReportModels.ProgressView p2 = jobService.submit("WEEKLY", LocalDate.of(2026, 11, 15),
                "P0001", true, "ds:电商:demo|sku:P0001");
        assertThat(jobService.runOne(p2.getJobId())).isTrue();
        verify(analyticsClient, atLeastOnce()).releaseLease(eq("tok-lease"), eq("ds-frozen-1"), anyString());
    }

    @Test
    void leaseFailureBlocksPublishAndZeroOutboxThenSucceedsOnRetry() {
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean()))
                .thenReturn(new ScopeTokenResponse("tok-fail-1", "sr-fail", 1L, 9999999999L, 9999999999L));
        when(analyticsClient.readiness(eq("tok-fail-1"), any()))
                .thenReturn(new AnalyticsReadinessResponse(true, null, "ready", false, "dv-fail-1",
                        "ds:电商:demo", "ds:电商:demo|sku:P0002",
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17), 20L, 1));
        Map<String, MetricValueView> metrics = Map.ofEntries(
                Map.entry("T", new MetricValueView("T", "有效评论数", "COUNT", 20d, 20L, "OK", null, null, null)),
                Map.entry("C", new MetricValueView("C", "情感已确认数", "COUNT", 20d, 20L, "OK", null, null, null)),
                Map.entry("N", new MetricValueView("N", "确认负面数", "COUNT", 4d, 4L, "OK", null, null, null)),
                Map.entry("K", new MetricValueView("K", "完整标签负面数", "COUNT", 4d, 4L, "OK", null, null, null)),
                Map.entry("POSITIVE", new MetricValueView("POSITIVE", "正向", "COUNT", 12d, 12L, "OK", null, null, null)),
                Map.entry("NEUTRAL", new MetricValueView("NEUTRAL", "中性", "COUNT", 4d, 4L, "OK", null, null, null)),
                Map.entry("NEGATIVE", new MetricValueView("NEGATIVE", "负向", "COUNT", 4d, 4L, "OK", null, null, null)),
                Map.entry("UNCONFIRMED", new MetricValueView("UNCONFIRMED", "未确认", "COUNT", 0d, 0L, "ZERO", null, null, null)),
                Map.entry("PSI", new MetricValueView("PSI", "PSI", "INDEX", 50.0d, null, "OK", 12L, 4L, null)),
                Map.entry("N/C", new MetricValueView("N/C", "N/C", "RATIO", 20.0d, null, "OK", 4L, 20L, null)),
                Map.entry("N/T", new MetricValueView("N/T", "N/T", "RATIO", 20.0d, null, "OK", 4L, 20L, null)),
                Map.entry("P/C", new MetricValueView("P/C", "P/C", "RATIO", 60.0d, null, "OK", 12L, 20L, null))
        );
        when(analyticsClient.query(eq("tok-fail-1"), any()))
                .thenReturn(new AnalyticsQueryResponse(
                        "q-fail-1", "ds:电商:demo", "OK", List.of(),
                        "l6-metric-contract-v3", "metric-policy-v1", "rv-fail-1", "dv-fail-1",
                        20L, 20L, 4L, 12L, 4L, 0L, 1.0d, 1.0d,
                        metrics, metrics, new PolicyVerdictView("FALSE", 0.0, List.of("flat"), "metric-policy-v1"),
                        List.of(), List.of(), List.of(), List.of("idx-1"), List.of()));
        when(analyticsClient.evidence(eq("tok-fail-1"), any()))
                .thenReturn(new AnalyticsEvidenceResponse(
                        "ev-fail", "OK", List.of(), "rv-fail-1", 1L, 0, 20, List.of()));
        when(analyticsClient.createSnapshot(eq("tok-fail-1"), any()))
                .thenReturn(new DataSnapshotView("ds-lease-fail-1", "ds:电商:demo", List.of("P0002"), List.of(),
                        LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17),
                        "l6-metric-contract-v3", "metric-policy-v1", "dv-fail-1", "rv-fail-1",
                        "dig", "sh", Map.of(), List.of(), List.of(), List.of(), "now", "later"));
        when(analyticsClient.acquireLeaseConfirmed(eq("tok-fail-1"), eq("ds-lease-fail-1"), anyString(), anyLong(), anyLong()))
                .thenThrow(new SnapshotLeaseUnavailableException("ds-lease-fail-1", "staged", "Analytics 租约接口超时"))
                .thenReturn(new SnapshotLeaseResponse("ds-lease-fail-1", "v1", "ACTIVE",
                        LocalDateTime.now().plusDays(37).toString()));

        long outboxBefore = outboxRepository.count();
        ReportModels.ProgressView p = jobService.submit("DAILY", LocalDate.of(2026, 11, 18),
                "P0002", false, "ds:电商:demo|sku:P0002");
        jobService.runOne(p.getJobId());

        ReportJob paused = jobRepository.findById(p.getJobId()).orElseThrow();
        assertThat(paused.getStatus()).isEqualTo(ReportModels.WAITING_DATA);
        assertThat(paused.getErrorCode()).isEqualTo("SNAPSHOT_LEASE_UNCONFIRMED");
        assertThat(paused.getCurrentVersionId()).isNull();
        // 租约失败时正式版本与 Outbox 均未生成，PREPARING 暂存行仍在
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
        assertThat(versionRepository.findFirstByRunIdAndStatusOrderByVersionNoDesc(
                paused.getLastRunId(), ReportVersionLedger.PREPARING)).isPresent();
        assertThat(versionRepository.findFirstByRunIdAndStatusOrderByVersionNoDesc(
                paused.getLastRunId(), ReportVersionLedger.PUBLISHED)).isEmpty();

        // 模拟到达重试时间并补偿重跑 -> 复用原暂存版本一次提交发布
        paused.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        jobRepository.saveAndFlush(paused);
        assertThat(jobService.runOne(p.getJobId())).isTrue();

        ReportJob published = jobRepository.findById(p.getJobId()).orElseThrow();
        assertThat(published.getStatus()).isEqualTo(ReportModels.PUBLISHED);
        assertThat(published.getCurrentVersionId()).isNotNull();
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore + 1);
    }

    @Test
    void weeklySchedulerComputesCrossMonthCrossYearAndIsIdempotent() {
        // 跨月：2026-03-02（周一） -> 上一完整周结束日 2026-03-01（周日，范围 2026-02-23..2026-03-01）
        assertThat(ReportScheduler.previousCompleteWeekEnd(LocalDate.of(2026, 3, 2)))
                .isEqualTo(LocalDate.of(2026, 3, 1));
        // 跨年：2026-01-05（周一） -> 上一完整周结束日 2026-01-04（周日，范围 2025-12-29..2026-01-04）
        assertThat(ReportScheduler.previousCompleteWeekEnd(LocalDate.of(2026, 1, 5)))
                .isEqualTo(LocalDate.of(2026, 1, 4));

        ReportProperties localProps = new ReportProperties();
        localProps.setEnabled(true);
        localProps.setWeeklySchedulerEnabled(true);
        localProps.setWeeklyDatasetKey("ds:电商:demo");

        Clock janClock = Clock.fixed(Instant.parse("2026-01-05T00:00:00Z"), ZoneOffset.UTC);
        ReportScheduler sched = new ReportScheduler(jobService, reportWorker, localProps, janClock);

        ReportModels.ProgressView first = sched.submitWeekly();
        ReportModels.ProgressView second = sched.submitWeekly();
        ReportModels.ProgressView catchUp = sched.catchUpWeekly(LocalDate.of(2026, 1, 7), false);

        assertThat(first).isNotNull();
        assertThat(second.getJobId()).isEqualTo(first.getJobId());
        assertThat(catchUp.getJobId()).isEqualTo(first.getJobId());
        assertThat(first.getReportType()).isEqualTo(ReportModels.WEEKLY);
        assertThat(first.getBizDate()).isEqualTo(LocalDate.of(2026, 1, 4));
    }

    @Test
    void accessGuardBlocksUnsignedForgedGatewayUserWhenSecretConfigured() throws Exception {
        ReportAccessGuard guard = new ReportAccessGuard(versionRepository, null);
        org.springframework.test.util.ReflectionTestUtils.setField(guard, "trustGatewayHeader", true);
        org.springframework.test.util.ReflectionTestUtils.setField(guard, "gatewaySecret", "prod-gw-secret");
        org.springframework.test.util.ReflectionTestUtils.setField(guard, "grantsConfig", "analyst=ds:电商:demo|sku:*");

        org.springframework.http.HttpHeaders forged = new org.springframework.http.HttpHeaders();
        forged.add("X-Authenticated-User", "analyst");
        assertThatThrownBy(() -> guard.requireRead(forged, "查看报告"))
                .hasMessageContaining("网关签名校验失败");
    }

    @Test
    void onDemandReportVerifiesMultiSkuAllProductsAndEmptyPlatformSnapshotSemantics() throws Exception {
        long outboxBefore = outboxRepository.count();
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean(), anyList()))
                .thenReturn(new ScopeTokenResponse("tok-multi", "sr-multi", 1L, 9999999999L, 9999999999L));

        // 1) 全盘报告（sku=null, skus=[]）试图引用单品快照（skus=["P0001"]）-> 409 拒绝
        when(analyticsClient.getSnapshot(eq("tok-multi"), eq("ds-single-only")))
                .thenReturn(new DataSnapshotView(
                        "ds-single-only", "ds:电商:demo", List.of("P0001"), List.of(),
                        LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 16),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-1", "rv-1",
                        "dig-single", "sh-single", Map.of("T", 30), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2027-01-12T10:00:00"));
        OnDemandReportRequest allReportWithSingleSnap = new OnDemandReportRequest(
                "idem-all-vs-single", "sess-s", "req-s1", "analyst", "DAILY", LocalDate.of(2026, 11, 15),
                "ds:电商:demo", "ds:电商:demo", null, List.of(), "ds-single-only", "dig-single",
                "全盘日报", "事实", "结论", Map.of("T", 30), List.of(), List.of(), List.of(), List.of(), List.of(),
                null, "sdv-1", "rv-1", "l6-metric-contract-v3",
                LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 15), List.of(), Boolean.TRUE);
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(allReportWithSingleSnap)))
                .andExpect(status().isConflict());

        // 2) 空平台筛选报告（platforms=[]，代表全平台范围）试图引用单平台快照（platforms=["京东"]）-> 409 拒绝
        when(analyticsClient.getSnapshot(eq("tok-multi"), eq("ds-jd-only")))
                .thenReturn(new DataSnapshotView(
                        "ds-jd-only", "ds:电商:demo", List.of("P0001", "P0002"), List.of("京东"),
                        LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 16),
                        "l6-metric-contract-v3", "metric-policy-v1", "sdv-2", "rv-2",
                        "dig-jd", "sh-jd", Map.of("T", 25), List.of(), List.of(), List.of(),
                        "2026-12-06T10:00:00", "2027-01-12T10:00:00"));
        OnDemandReportRequest emptyPlatReportWithFilteredSnap = new OnDemandReportRequest(
                "idem-allplat-vs-jd", "sess-s", "req-s2", "analyst", "DAILY", LocalDate.of(2026, 11, 15),
                "ds:电商:demo|skus:P0001,P0002", "ds:电商:demo", "P0001,P0002", List.of("P0002", "P0001"),
                "ds-jd-only", "dig-jd",
                "多品日报", "事实", "结论", Map.of("T", 25), List.of(), List.of(), List.of(), List.of(), List.of(),
                null, "sdv-2", "rv-2", "l6-metric-contract-v3",
                LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 15), List.of(), Boolean.TRUE);
        mockMvc.perform(post("/internal/v1/reports/on-demand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(emptyPlatReportWithFilteredSnap)))
                .andExpect(status().isConflict());
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    }

    @Test
    void xxlJobReadinessExclusivelyPollsWaitingWeeklyJobsWithoutWorkerDualScan() {
        when(authClient.issueScopeToken(anyString(), anyString(), anyList(), anyBoolean()))
                .thenReturn(new ScopeTokenResponse("tok-xxl-w", "sr-w", 1L, 9999999999L, 9999999999L));
        // 先让 readiness 返回未就绪，使得周报进入 WAITING_DATA 状态
        when(analyticsClient.readiness(eq("tok-xxl-w"), any()))
                .thenReturn(new AnalyticsReadinessResponse(false, "DATA_MISSING", "not ready", false, null,
                        "ds:电商:demo", "ds:电商:demo|sku:P0009",
                        LocalDate.of(2026, 11, 24), LocalDate.of(2026, 12, 1), 0L, 0));

        ReportModels.ProgressView submitted = jobService.submit(
                "WEEKLY", LocalDate.of(2026, 11, 30), "P0009", false, "ds:电商:demo|sku:P0009");
        jobService.runOne(submitted.getJobId());
        ReportJob waiting = jobRepository.findById(submitted.getJobId()).orElseThrow();
        assertThat(waiting.getStatus()).isEqualTo(ReportModels.WAITING_DATA);
        waiting.setNextAttemptAt(LocalDateTime.now().minusSeconds(2));
        jobRepository.saveAndFlush(waiting);

        boolean prevFlag = reportProperties.isXxlJobEnabled();
        try {
            reportProperties.setXxlJobEnabled(true);
            // 开启 XXL-JOB 接管后，本地 Worker 的 runDue() 不再重复复查 WAITING_DATA 状态的自动周报
            int workerRan = jobService.runDue();
            assertThat(workerRan).isZero();
            assertThat(jobRepository.findById(submitted.getJobId()).orElseThrow().getWaitChecks()).isEqualTo(1);

            // 由 XXL-JOB voicemindWeeklyReadinessJob 巡检入口推进复查，waitChecks 递增为 2
            xxlJobHandlers.voicemindWeeklyReadinessJob();
            assertThat(jobRepository.findById(submitted.getJobId()).orElseThrow().getWaitChecks()).isEqualTo(2);
        } finally {
            reportProperties.setXxlJobEnabled(prevFlag);
        }
    }
}
