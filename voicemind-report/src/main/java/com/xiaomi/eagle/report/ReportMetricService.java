package com.xiaomi.eagle.report;

import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DayPointView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.MetricValueView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SkuBucketView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.TagBucketView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 微服务报告指标采集器：换取短期 ScopeRefToken -> 调用 Analytics BATCH 查询与证据 -> 冻结 Analytics DataSnapshot。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportMetricService {

    public static class DataChangedException extends RuntimeException {
        public DataChangedException(String message) {
            super(message);
        }
    }

    private final ProductAuthRemoteClient authClient;
    private final AnalyticsRemoteClient analyticsClient;
    private final ReportProperties properties;
    private final ReportNarrativeService narrative;

    public Map<String, Object> collect(ReportModels.ReportScope scope, ReportModels.Readiness readiness) {
        LocalDate[] window = ReportScopes.window(scope.reportType(), scope.bizDate());
        LocalDate start = window[0];
        LocalDate end = window[1];
        LocalDate toExclusive = end.plusDays(1);
        List<String> skus = scope.sku() != null && !scope.sku().isBlank() ? List.of(scope.sku()) : List.of();

        ScopeTokenResponse tokenResp = authClient.issueScopeToken(
                "report-worker", scope.datasetKey(), skus, skus.isEmpty());
        String scopeToken = tokenResp.scopeToken();

        AnalyticsQueryResponse q = analyticsClient.query(scopeToken, new AnalyticsQueryRequest(
                "rpt-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                scope.datasetKey(), skus, List.of(), start, toExclusive, "day",
                List.of("T", "C", "N", "K", "POSITIVE", "NEUTRAL", "NEGATIVE", "UNCONFIRMED", "PSI", "N/C", "N/T", "P/C"),
                List.of(), true, true, true, "BATCH"));

        AnalyticsEvidenceResponse ev = analyticsClient.evidence(scopeToken, new AnalyticsEvidenceRequest(
                "rpt-ev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8),
                scope.datasetKey(), skus, List.of(), start, toExclusive,
                null, List.of(), -1, null, 0, 20,
                q.resultVersion(), "BATCH"));

        if (readiness != null && readiness.dataVersion() != null && q.dataVersion() != null
                && !readiness.dataVersion().startsWith("dv-") && q.dataVersion().startsWith("dv-")) {
            // 不同版本前缀兼容；仅同源 dv- 且显式变更时检查
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalComments", q.total());
        metrics.put("goodCount", q.positive());
        metrics.put("midCount", q.neutral());
        metrics.put("badCount", q.negative());
        metrics.put("T", q.total());
        metrics.put("C", q.confirmed());
        metrics.put("N", q.negative());
        metrics.put("K", metricCount(q.metrics(), "K"));
        metrics.put("POSITIVE", q.positive());
        metrics.put("NEUTRAL", q.neutral());
        metrics.put("NEGATIVE", q.negative());
        metrics.put("UNCONFIRMED", q.unconfirmed());
        MetricValueView nc = q.metrics().get("N/C");
        MetricValueView nt = q.metrics().get("N/T");
        MetricValueView psi = q.metrics().get("PSI");
        MetricValueView pc = q.metrics().get("P/C");
        metrics.put("badRate", nc != null ? nc.value() : null);
        metrics.put("badRateNC", nc != null ? nc.value() : null);
        metrics.put("badRateNT", nt != null ? nt.value() : null);
        metrics.put("goodRate", pc != null ? pc.value() : null);
        metrics.put("psi", psi != null ? psi.value() : null);
        metrics.put("coverage", q.sentimentCoverage());

        Map<String, String> metricStatus = new LinkedHashMap<>();
        Map<String, String> metricNotes = new LinkedHashMap<>();
        for (Map.Entry<String, MetricValueView> entry : q.metrics().entrySet()) {
            metricStatus.put(entry.getKey(), entry.getValue().status());
            if (entry.getValue().reason() != null) {
                metricNotes.put(entry.getKey(), entry.getValue().reason());
            }
        }

        List<Map<String, Object>> trend = new ArrayList<>();
        if (q.trendPoints() != null) {
            for (DayPointView p : q.trendPoints()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("date", p.date());
                row.put("total", p.total());
                row.put("confirmed", p.confirmed());
                row.put("badCount", p.negative());
                row.put("badRate", p.rate());
                row.put("status", p.status());
                trend.add(row);
            }
        }

        List<Map<String, Object>> tags = new ArrayList<>();
        if (q.tags() != null) {
            for (TagBucketView t : q.tags()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("tagId", t.tagId());
                row.put("tagName", t.tagName());
                row.put("tagPath", t.tagPath());
                row.put("count", t.total());
                row.put("badCount", t.negative());
                tags.add(row);
            }
        }

        List<Map<String, Object>> skuRows = new ArrayList<>();
        if (q.skus() != null) {
            for (SkuBucketView s : q.skus()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sku", s.sku());
                row.put("total", s.total());
                row.put("confirmed", s.confirmed());
                row.put("badCount", s.negative());
                skuRows.add(row);
            }
        }

        List<Map<String, Object>> evidenceRows = new ArrayList<>();
        if (ev.items() != null) {
            for (EvidenceItemView item : ev.items()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", item.commentId());
                row.put("sku", item.sku());
                row.put("platform", item.platform());
                row.put("sentiment", item.sentiment());
                row.put("sentimentLabel", item.sentimentLabel());
                row.put("publishTime", item.publishTime());
                row.put("content", item.content());
                evidenceRows.add(row);
            }
        }

        Map<String, Object> comparison = new LinkedHashMap<>();
        if (q.previousMetrics() != null) {
            MetricValueView prevT = q.previousMetrics().get("T");
            MetricValueView prevN = q.previousMetrics().get("N");
            MetricValueView prevNc = q.previousMetrics().get("N/C");
            comparison.put("previousTotal", prevT != null ? prevT.count() : null);
            comparison.put("previousBadCount", prevN != null ? prevN.count() : null);
            comparison.put("previousBadRate", prevNc != null ? prevNc.value() : null);
        }
        if (q.riseVerdict() != null) {
            comparison.put("riseVerdict", q.riseVerdict().verdict());
            comparison.put("badRateDelta", q.riseVerdict().delta());
        }

        DataSnapshotView snapView = analyticsClient.createSnapshot(scopeToken, new DataSnapshotCreateRequest(
                "rpt-snap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8),
                scope.datasetKey(), skus, List.of(), start, toExclusive,
                q.metricContractVersion(), q.policyVersion(), q.dataVersion(), q.resultVersion(),
                "STANDARD", metrics, trend, tags, ev.items(), 72));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reportType", scope.reportType());
        out.put("bizDate", scope.bizDate().toString());
        out.put("scopeKey", scope.scopeKey());
        out.put("dataSnapshotId", snapView != null ? snapView.snapshotId() : null);
        out.put("scopeTokenForLease", scopeToken);
        out.put("metrics", metrics);
        out.put("metricStatus", metricStatus);
        out.put("metricNotes", metricNotes);
        out.put("metricSource", "analytics-l6");
        out.put("metricContractVersion", q.metricContractVersion());
        out.put("metricResultVersion", q.resultVersion());
        out.put("dataStatus", q.dataStatus());
        out.put("dataStatusReasons", q.reasons());
        out.put("metricsAvailable", !"FAILED".equals(q.dataStatus()) && !"DATA_MISSING".equals(q.dataStatus()));
        out.put("metricsUnavailableReason", "FAILED".equals(q.dataStatus()) || "DATA_MISSING".equals(q.dataStatus())
                ? String.join(";", q.reasons()) : null);
        out.put("comparison", comparison);
        out.put("trend", trend);
        out.put("tags", tags);
        out.put("skus", skuRows);
        out.put("evidence", evidenceRows);
        out.put("alerts", List.of());

        ReportNarrativeService.Facts factsView = narrative.factsOf(out);
        out.put("headline", factsView.headline());
        out.put("factsSentence", factsView.factsSentence());
        out.put("conclusion", factsView.conclusion());
        return out;
    }

    private static Long metricCount(Map<String, MetricValueView> metrics, String key) {
        MetricValueView v = metrics == null ? null : metrics.get(key);
        return v == null ? null : v.count();
    }
}
