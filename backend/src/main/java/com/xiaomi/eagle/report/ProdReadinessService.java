package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 生产就绪判定（{@code eagle.report.readiness-mode=prod}）：按目标业务日期和范围，
 * 分别核对 Spark 批次完成、NLP 复核结束、ES 水位覆盖且目标索引可查询。
 *
 * <p>三个适配器都走 HTTP，约定的返回：
 * <pre>
 * Spark  GET {spark}/api/readiness?date=2026-11-13&amp;range=all
 *        {"finished":true,"watermark":"2026-11-13T23:00:00","count":180}
 * NLP    GET {nlp}/api/readiness?date=2026-11-13&amp;range=all
 *        {"reviewDone":true,"lowConfidencePending":0}
 * ES     GET {es}/api/readiness?date=2026-11-13&amp;range=all
 *        {"queryable":true,"watermark":"2026-11-13T23:59:59","count":180}
 * </pre>
 *
 * <p>探测失败（连不上、超时、5xx）一律按「该环节未就绪」处理，任务回到 WAITING_DATA 继续等，
 * 不会因为上游抖动就把日报判死。三项齐备才取数；条数取 ES 的值，作为后续取数一致性校验的基准。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "eagle.report.readiness-mode", havingValue = "prod")
public class ProdReadinessService implements ReportReadinessPort {

    private final ReportProperties properties;
    private final ObjectMapper objectMapper;
    private final com.xiaomi.eagle.search.es.EsProperties esProperties;
    private final org.springframework.beans.factory.ObjectProvider<com.xiaomi.eagle.search.sync.ReviewSyncService> syncProvider;
    private final HttpClient client = HttpClient.newHttpClient();

    @Override
    public ReportModels.Readiness check(ReportModels.ReportScope scope) {
        LocalDate bizDate = scope.bizDate();
        Map<String, String> covered = new LinkedHashMap<>();
        covered.put("current", "MISSING");
        covered.put("compare", "MISSING");
        covered.put("trend", "MISSING");

        JsonNode spark = probe("spark", properties.getUpstreamSparkUrl(), scope);
        if (spark == null || !spark.path("finished").asBoolean(false)) {
            return blocked(scope, DataReadinessService.BLOCK_SPARK,
                    "Spark 批次未完成：" + reasonOf(spark), covered);
        }
        JsonNode nlp = probe("nlp", properties.getUpstreamNlpUrl(), scope);
        if (nlp == null || !nlp.path("reviewDone").asBoolean(false)
                || nlp.path("lowConfidencePending").asInt(0) > 0) {
            return blocked(scope, DataReadinessService.BLOCK_NLP,
                    "NLP 复核未结束：" + reasonOf(nlp), covered);
        }
        JsonNode es = probe("es", properties.getUpstreamEsUrl(), scope);
        if (es == null || !es.path("queryable").asBoolean(false)) {
            return blocked(scope, DataReadinessService.BLOCK_ES,
                    "ES 目标索引不可查询：" + reasonOf(es), covered);
        }

        LocalDate esWatermark = date(es.path("watermark").asText(null));
        if (esWatermark != null && esWatermark.isBefore(bizDate)) {
            return blocked(scope, DataReadinessService.BLOCK_ES,
                    "ES 水位 " + esWatermark + " 未覆盖业务日期 " + bizDate, covered);
        }
        // 上游说就绪只是第一步：索引同步凭据没追平，日报取数照样会少数据（生产模式也复用同一份凭据）
        String syncNote = indexSyncBlock(scope);
        if (syncNote != null) {
            return blocked(scope, DataReadinessService.BLOCK_ES, syncNote, covered);
        }

        LocalDate sparkWatermark = date(spark.path("watermark").asText(null));
        covered.put("current", "COVERED");
        covered.put("compare", "COVERED");
        covered.put("trend", "COVERED");

        long count = es.path("count").asLong(spark.path("count").asLong(0L));
        String dataVersion = "spark=" + text(spark.path("batchId")) + "|es=" + text(es.path("indexVersion"))
                + "|watermark=" + esWatermark + "|count=" + count + "|scope=" + scope.scopeKey();
        ReportModels.Readiness.Credential credential = new ReportModels.Readiness.Credential(
                scope.datasetKey(), bizDate, bizDate, bizDate.plusDays(1), dataVersion,
                sparkWatermark == null ? null : sparkWatermark.atStartOfDay(), true, count, null,
                count == 0L ? "ES 已确认 " + bizDate + " 零评论" : null,
                null, null, covered);
        return ReportModels.Readiness.ready(credential);
    }

    /** 返回 null 表示索引同步已追平；否则返回阻塞说明。 */
    private String indexSyncBlock(ReportModels.ReportScope scope) {
        if (!esProperties.isEnabled() || !esProperties.getRead().isReport()) {
            return null;
        }
        com.xiaomi.eagle.search.sync.ReviewSyncService sync = syncProvider.getIfAvailable();
        if (sync == null) {
            return "ES 已接管日报取数但同步服务不可用，无法核对索引完成凭据";
        }
        try {
            List<LocalDate> days = new ArrayList<>();
            days.add(scope.bizDate());
            if (ReportModels.WEEKLY.equals(scope.reportType())) {
                LocalDate monday = scope.bizDate()
                        .with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
                for (int i = 0; i < 7; i++) {
                    days.add(monday.plusDays(i));
                }
            }
            List<String> missing = new ArrayList<>();
            for (LocalDate day : days) {
                com.xiaomi.eagle.search.sync.ReviewSyncService.DayCoverage coverage =
                        sync.coverage(scope.datasetKey(), day);
                if (!coverage.ready()) {
                    missing.add(day + "(" + coverage.status() + " " + coverage.indexed() + "/"
                            + coverage.expected() + ")");
                }
            }
            return missing.isEmpty() ? null : "索引同步凭据未就绪：" + String.join("、", missing);
        } catch (RuntimeException e) {
            return "索引同步凭据核对失败：" + e.getMessage();
        }
    }

    private ReportModels.Readiness blocked(ReportModels.ReportScope scope, String stage, String note,
                                           Map<String, String> covered) {
        log.info("prod readiness blocked scope={} stage={} note={}", scope.scopeKey(), stage, note);
        return ReportModels.Readiness.waiting(new ReportModels.Readiness.Credential(
                scope.datasetKey(), scope.bizDate(), scope.bizDate(), scope.bizDate().plusDays(1),
                null, null, false, 0L, stage, note, null, null, covered));
    }

    private JsonNode probe(String name, String base, ReportModels.ReportScope scope) {
        if (base == null || base.isBlank()) {
            log.debug("upstream {} url not configured", name);
            return null;
        }
        String url = base + (base.contains("?") ? "&" : "?")
                + "date=" + scope.bizDate()
                + "&range=" + (scope.sku() == null ? "all" : "sku:" + scope.sku())
                + "&dataset=" + scope.datasetKey();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(properties.getUpstreamTimeoutMs()))
                    .GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return null;
            }
            return objectMapper.readTree(response.body());
        } catch (Exception e) {
            log.debug("upstream {} probe failed: {}", name, e.getMessage());
            return null;
        }
    }

    private static String reasonOf(JsonNode node) {
        if (node == null) {
            return "探针不可用";
        }
        String reason = node.path("reason").asText(null);
        return reason == null ? "未返回就绪标记" : reason;
    }

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? "-" : node.asText();
    }

    private static LocalDate date(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return raw.length() > 10 ? LocalDateTime.parse(raw).toLocalDate() : LocalDate.parse(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
