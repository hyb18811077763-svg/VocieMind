package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.analytics.DataSnapshotService;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import com.xiaomi.eagle.ai.v2.harness.LocalAnalyticsPort;
import com.xiaomi.eagle.report.ReportOnDemandService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单体回迁核心链路验收：AI 生成的不可变 DataSnapshot 由报告模块在同一进程内引用并幂等发布，
 * 不再经过 analytics/report 两个 HTTP 服务。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:monolith_ai_report;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.file.tick-ms=3600000",
        "eagle.report.analysis-attempts=1",
        "eagle.report.oss.enabled=false",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false",
        "voicemind.ai.redis.enabled=false"
})
class LocalAnalyticsAndOnDemandReportTest {

    @Autowired
    private LocalAnalyticsPort analyticsPort;

    @Autowired
    private DataSnapshotService snapshotService;

    @Autowired
    private ReportOnDemandService onDemandReportService;

    @Test
    void localSnapshotIsPersistedAndReferencedByIdempotentOnDemandReport() {
        // ① 单体 Analytics 适配器签发进程内范围凭据，不再需要 HMAC 或 Redis ScopeRef。
        ScopeTokenResponse token = analyticsPort.issueScopeToken(
                "ai-harness", "ds:美妆:demo", List.of("7001"), false, List.of());
        assertNotNull(token.scopeToken());
        assertTrue(token.scopeToken().startsWith("local-scope-"));

        // ② 冻结不可变快照：ID 必须以 ds- 开头，且带内容摘要供报告发布对账。
        DataSnapshotView snapshot = snapshotService.createSnapshot(new DataSnapshotCreateRequest(
                "req-local-snap-1", "ds:美妆:demo", List.of("7001"), List.of(),
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 25),
                "l6-metric-contract-v3", "metric-policy-v1", "sdv-local-1", "rv-local-1", "STANDARD",
                Map.of("T", 120, "C", 100, "N", 20),
                List.of(Map.of("date", "2026-11-20", "total", 120, "negative", 20)),
                List.of(Map.of("tagName", "物流配送", "negativeCount", 12)),
                List.of(),
                72));
        assertTrue(snapshot.snapshotId().startsWith("ds-"));
        assertFalse(snapshot.contentDigest().isBlank());
        assertNotNull(snapshotService.getAuthorizedSnapshot(snapshot.snapshotId(), null));

        // ③ 报告模块在同一进程内引用该快照并发布版本。
        ReportContractDtos.OnDemandReportRequest request = reportRequest(
                "ondemand:local-1", snapshot, "物流问题需重点跟踪");
        ReportContractDtos.OnDemandReportResponse saved = onDemandReportService.save(request);
        assertNotNull(saved.versionId());
        assertTrue(saved.created());
        assertEquals("ds:美妆:demo|sku:7001", saved.scopeKey());

        // ④ 同幂等键同内容重放：复用原版本，不产生第二份报告。
        ReportContractDtos.OnDemandReportResponse replayed = onDemandReportService.save(
                reportRequest("ondemand:local-1", snapshot, "物流问题需重点跟踪"));
        assertEquals(saved.versionId(), replayed.versionId());
        assertFalse(replayed.created());
        assertTrue(onDemandReportService.findByIdempotencyKey("ondemand:local-1").isPresent());

        // ⑤ 同幂等键不同内容：返回冲突，不覆盖已发布版本。
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> onDemandReportService.save(reportRequest("ondemand:local-1", snapshot, "另一份结论")));
        assertEquals(409, conflict.getCode());
    }

    private static ReportContractDtos.OnDemandReportRequest reportRequest(
            String idempotencyKey, DataSnapshotView snapshot, String conclusion) {
        LocalDate from = snapshot.fromInclusive();
        LocalDate to = snapshot.toExclusive().minusDays(1);
        return new ReportContractDtos.OnDemandReportRequest(
                idempotencyKey, "sess-local-1", "req-local-1", "owner-1",
                "DAILY", to, "ds:美妆:demo|sku:7001", "ds:美妆:demo", "7001", List.of("7001"),
                snapshot.snapshotId(), snapshot.contentDigest(),
                "客户之声日报（7001 · " + from + " ~ " + to + "）",
                "本期共 120 条评论，负面 20 条。", conclusion,
                Map.of("T", 120, "N", 20, "N/T", 16.67),
                List.of(Map.of("date", "2026-11-20", "total", 120, "negative", 20)),
                List.of("物流配送负面占比最高"),
                List.of(Map.of("commentId", 1L, "content", "物流太慢")),
                List.of("复核物流时效"),
                List.of("SCOPE_OK", "METRIC_VERSION_OK", "EVIDENCE_OK"),
                "snap-local-1", snapshot.dataVersion(), snapshot.resultVersion(),
                "l6-metric-contract-v3", from, to, List.of(), true);
    }
}
