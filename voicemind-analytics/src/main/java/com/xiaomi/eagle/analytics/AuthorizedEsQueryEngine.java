package com.xiaomi.eagle.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsEvidenceResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsQueryResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.AnalyticsReadinessResponse;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DayPointView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.MetricValueView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.PolicyVerdictView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SkuBucketView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.TagBucketView;
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 授权查询与 MetricContract v3 引擎：统一 baseQuery + 月度索引解析 + PIT/单次聚合口径 + 策略对比 + 证据分页。
 */
@Slf4j
@Service
public class AuthorizedEsQueryEngine {

    public static final String METRIC_CONTRACT_VERSION = "l6-metric-contract-v3";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    private final EsAnalyticsSearchClient esClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String indexPrefix;
    private final String readAlias;
    private final boolean sandbox;
    private final boolean monthlyIndex;
    private final String explicitReadIndex;
    private final long minSample;
    private final double coverageThreshold;
    private final double minDelta;
    private final String policyVersion;

    public AuthorizedEsQueryEngine(
            EsAnalyticsSearchClient esClient,
            @Value("${voicemind.analytics.es.index-prefix:eagle-mvp-reviews-official-v2}") String indexPrefix,
            @Value("${voicemind.analytics.es.read-alias:eagle-mvp-reviews-official}") String readAlias,
            @Value("${voicemind.analytics.es.sandbox:true}") boolean sandbox,
            @Value("${voicemind.analytics.es.monthly-index:true}") boolean monthlyIndex,
            @Value("${voicemind.analytics.es.read-index:}") String explicitReadIndex,
            @Value("${voicemind.analytics.metrics.min-sample:20}") long minSample,
            @Value("${voicemind.analytics.metrics.coverage-threshold:0.6}") double coverageThreshold,
            @Value("${voicemind.analytics.metrics.min-delta:2.0}") double minDelta,
            @Value("${voicemind.analytics.metrics.policy-version:metric-policy-v1}") String policyVersion) {
        this.esClient = esClient;
        this.indexPrefix = indexPrefix;
        this.readAlias = readAlias;
        this.sandbox = sandbox;
        this.monthlyIndex = monthlyIndex;
        this.explicitReadIndex = explicitReadIndex;
        this.minSample = minSample;
        this.coverageThreshold = coverageThreshold;
        this.minDelta = minDelta;
        this.policyVersion = policyVersion;
    }

    public AnalyticsQueryResponse query(AnalyticsQueryRequest req, ScopeRefRecord scopeRecord) {
        LocalDate from = req.fromInclusive() != null ? req.fromInclusive() : LocalDate.now(ZONE).minusDays(7);
        LocalDate to = req.toExclusive() != null ? req.toExclusive() : LocalDate.now(ZONE);
        if (!to.isAfter(from)) {
            to = from.plusDays(1);
        }
        List<String> effectiveSkus = effectiveSkus(req.skus(), scopeRecord);
        PeriodComputation current = computePeriod(
                req.datasetKey(), effectiveSkus, req.platforms(), from, to,
                req.tagIds(), req.includeTrend(), req.includeTags());

        Map<String, MetricValueView> previousMetrics = null;
        PolicyVerdictView riseVerdict = null;
        if (req.includePrevious()) {
            long days = Math.max(1L, ChronoUnit.DAYS.between(from, to));
            LocalDate prevFrom = from.minusDays(days);
            PeriodComputation prev = computePeriod(
                    req.datasetKey(), effectiveSkus, req.platforms(), prevFrom, from,
                    req.tagIds(), false, false);
            previousMetrics = prev.metrics;
            riseVerdict = evaluateRise(current, prev);
        }

        return new AnalyticsQueryResponse(
                req.requestId(),
                req.datasetKey(),
                current.dataStatus,
                current.reasons,
                METRIC_CONTRACT_VERSION,
                policyVersion,
                current.resultVersion,
                current.dataVersion,
                current.total,
                current.confirmed,
                current.negative,
                current.positive,
                current.neutral,
                current.unconfirmed,
                current.sentimentCoverage,
                current.tagCoverage,
                current.metrics,
                previousMetrics,
                riseVerdict,
                current.trendPoints,
                current.tags,
                current.skus,
                current.targetIndices,
                current.missingIndices
        );
    }

    public AnalyticsEvidenceResponse evidence(AnalyticsEvidenceRequest req, ScopeRefRecord scopeRecord) {
        LocalDate from = req.fromInclusive() != null ? req.fromInclusive() : LocalDate.now(ZONE).minusDays(7);
        LocalDate to = req.toExclusive() != null ? req.toExclusive() : LocalDate.now(ZONE);
        if (!to.isAfter(from)) {
            to = from.plusDays(1);
        }
        List<String> effectiveSkus = effectiveSkus(req.skus(), scopeRecord);
        IndexResolution idx = resolveIndices(from, to);
        if (idx.existingIndices.isEmpty()) {
            return new AnalyticsEvidenceResponse(req.requestId(), "DATA_MISSING",
                    List.of("MISSING_INDEX:" + idx.missingIndices), req.resultVersion(),
                    0L, Math.max(0, req.page()), Math.max(1, req.size()), List.of());
        }

        int page = Math.max(0, req.page());
        int size = Math.min(100, Math.max(1, req.size()));
        ObjectNode body = mapper.createObjectNode();
        body.put("from", page * size);
        body.put("size", size);
        body.put("track_total_hits", true);
        ObjectNode boolQuery = buildBaseBoolQuery(req.datasetKey(), effectiveSkus, req.platforms(), from, to);
        ArrayNode filters = (ArrayNode) boolQuery.path("bool").path("filter");
        if (req.sentiment() != null) {
            filters.addObject().putObject("term").put("sentiment", req.sentiment());
        }
        if (req.tagIds() != null && !req.tagIds().isEmpty()) {
            ObjectNode nested = filters.addObject().putObject("nested");
            nested.put("path", "tags");
            nested.putObject("query").putObject("terms").set("tags.tagId", mapper.valueToTree(req.tagIds()));
        }
        if (req.keyword() != null && !req.keyword().isBlank()) {
            filters.addObject().putObject("match_phrase").put("content", req.keyword().trim());
        }
        body.set("query", boolQuery);
        ArrayNode sort = body.putArray("sort");
        sort.addObject().putObject("publishTime").put("order", "desc");

        try {
            JsonNode resp = esClient.search(idx.existingIndices, body);
            long total = resp.path("hits").path("total").path("value").asLong(0L);
            List<EvidenceItemView> items = new ArrayList<>();
            for (JsonNode hit : resp.path("hits").path("hits")) {
                JsonNode src = hit.path("_source");
                List<Long> tagIds = new ArrayList<>();
                for (JsonNode t : src.path("tags")) {
                    if (t.hasNonNull("tagId")) {
                        tagIds.add(t.get("tagId").asLong());
                    }
                }
                long publishEpoch = src.path("publishTime").asLong(0L);
                String publishIso = publishEpoch > 0
                        ? Instant.ofEpochMilli(publishEpoch).atZone(ZONE).toLocalDateTime().toString()
                        : src.path("bizDate").asText("");
                items.add(new EvidenceItemView(
                        src.path("commentId").asLong(0L),
                        src.path("platformCommentId").asText(hit.path("_id").asText("")),
                        req.resultVersion() != null ? req.resultVersion() : "live",
                        src.path("sku").asText(""),
                        src.path("source").asText(""),
                        src.path("sentimentLabel").asText(""),
                        src.hasNonNull("sentiment") ? src.get("sentiment").asInt() : null,
                        publishIso,
                        src.path("content").asText(""),
                        tagIds
                ));
            }
            String status = idx.missingIndices.isEmpty() ? "OK" : "PARTIAL";
            return new AnalyticsEvidenceResponse(req.requestId(), status,
                    idx.missingIndices.isEmpty() ? List.of() : List.of("MISSING_INDEX:" + idx.missingIndices),
                    req.resultVersion(), total, page, size, items);
        } catch (Exception e) {
            log.warn("ES evidence 查询失败: {}", e.getMessage());
            return new AnalyticsEvidenceResponse(req.requestId(), "FAILED",
                    List.of("ES_QUERY_FAILED:" + e.getMessage()), req.resultVersion(),
                    0L, page, size, List.of());
        }
    }

    public AnalyticsReadinessResponse readiness(AnalyticsReadinessRequest req, ScopeRefRecord scopeRecord) {
        LocalDate from = req.fromInclusive() != null ? req.fromInclusive() : LocalDate.now(ZONE).minusDays(7);
        LocalDate to = req.toExclusive() != null ? req.toExclusive() : LocalDate.now(ZONE);
        if (!to.isAfter(from)) {
            to = from.plusDays(1);
        }
        List<String> effectiveSkus = effectiveSkus(req.skus(), scopeRecord);
        IndexResolution idx = resolveIndices(from, to);
        if (idx.existingIndices.isEmpty()) {
            return new AnalyticsReadinessResponse(
                    false, "DATA_MISSING", "目标时间窗口索引缺失: " + idx.missingIndices,
                    false, "dv-missing", req.datasetKey(), req.scopeKey(), from, to, 0L, 0);
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", true);
        body.set("query", buildBaseBoolQuery(req.datasetKey(), effectiveSkus, req.platforms(), from, to));
        ObjectNode aggsNode = body.putObject("aggs");
        aggsNode.putObject("maxDocVersion").putObject("max").put("field", "docVersion");
        aggsNode.putObject("sumDocVersion").putObject("sum").put("field", "docVersion");
        aggsNode.putObject("maxSeqNo").putObject("max").put("field", "_seq_no");
        aggsNode.putObject("sumSeqNo").putObject("sum").put("field", "_seq_no");
        addSourceIndexAggregation(aggsNode);
        try {
            // ① 使用与正式查询完全一致的 baseQuery 探测命中文档数、docVersion 与 ES 分片序列修订号（_seq_no）。
            JsonNode resp = esClient.search(idx.existingIndices, body);
            if (resp.path("timed_out").asBoolean() || resp.path("_shards").path("failed").asInt() > 0) {
                throw new IllegalStateException("ES 返回部分结果，无法确认源数据版本");
            }
            long count = resp.path("hits").path("total").path("value").asLong(0L);
            JsonNode aggs = resp.path("aggregations");
            long maxDocVer = aggs.has("maxDocVersion")
                    ? aggs.path("maxDocVersion").path("value").asLong(0L)
                    : aggs.path("max_doc_ver").path("value").asLong(0L);
            long sumDocVer = aggs.path("sumDocVersion").path("value").asLong(0L);
            long maxSeqNo = aggs.path("maxSeqNo").path("value").asLong(0L);
            long sumSeqNo = aggs.path("sumSeqNo").path("value").asLong(0L);
            // ② 汇总文档数、docVersion 极值/总和与 _seq_no 极值/总和生成源数据修订号，原位补数或重跑标签时也会立即推进。
            String dataVersion = computeSourceDataVersion(
                    req.datasetKey(), effectiveSkus, req.platforms(), from, to,
                    count, maxDocVer, sumDocVer, maxSeqNo, sumSeqNo, sourceIndexSignature(aggs));
            return new AnalyticsReadinessResponse(
                    true, null, count == 0 ? "窗口无新增评论（零评论就绪）" : "数据就绪",
                    count == 0L, dataVersion, req.datasetKey(), req.scopeKey(), from, to,
                    count, idx.existingIndices.size());
        } catch (Exception e) {
            return new AnalyticsReadinessResponse(false, "READINESS_ERROR",
                    "ES 就绪度检查失败: " + e.getMessage(), false, null,
                    req.datasetKey(), req.scopeKey(), from, to, 0L, 0);
        }
    }

    private PeriodComputation computePeriod(String datasetKey,
                                            List<String> skus,
                                            List<String> platforms,
                                            LocalDate from,
                                            LocalDate to,
                                            List<Long> tagIds,
                                            boolean includeTrend,
                                            boolean includeTags) {
        IndexResolution idx = resolveIndices(from, to);
        List<String> reasons = new ArrayList<>();
        if (!idx.missingIndices.isEmpty()) {
            reasons.add("MISSING_INDEX:" + String.join(",", idx.missingIndices));
        }
        if (idx.existingIndices.isEmpty()) {
            return PeriodComputation.unavailable("DATA_MISSING", reasons, idx.targetIndices, idx.missingIndices);
        }

        ObjectNode body = buildMetricsAggBody(datasetKey, skus, platforms, from, to, tagIds, includeTrend, includeTags);
        String pitId = null;
        try {
            pitId = esClient.openPit(idx.existingIndices, "1m");
            JsonNode resp = (pitId != null)
                    ? esClient.searchWithPit(pitId, "1m", body)
                    : esClient.search(idx.existingIndices, body);

            JsonNode shards = resp.path("_shards");
            int failedShards = shards.path("failed").asInt(0);
            boolean timedOut = resp.path("timed_out").asBoolean(false);
            String status = "OK";
            if (failedShards > 0 || timedOut) {
                status = "DEGRADED";
                reasons.add("SHARD_OR_TIMEOUT:failed=" + failedShards + ",timedOut=" + timedOut);
            } else if (!idx.missingIndices.isEmpty()) {
                status = "PARTIAL";
            }

            JsonNode aggs = resp.path("aggregations");
            long total = resp.path("hits").path("total").path("value").asLong(0L);
            long confirmed = aggs.path("confirmed").path("doc_count").asLong(0L);
            long negative = aggs.path("negative").path("doc_count").asLong(0L);
            long kNeg = aggs.path("kNeg").path("doc_count").asLong(0L);
            long tagged = aggs.path("tagged").path("doc_count").asLong(0L);
            boolean tagSpecified = tagIds != null && !tagIds.isEmpty();
            long tagHits = tagSpecified ? aggs.path("tagHit").path("doc_count").asLong(0L) : 0L;
            long maxDocVer = aggs.path("maxDocVersion").path("value").asLong(0L);
            long sumDocVer = aggs.path("sumDocVersion").path("value").asLong(0L);
            long maxSeqNo = aggs.path("maxSeqNo").path("value").asLong(0L);
            long sumSeqNo = aggs.path("sumSeqNo").path("value").asLong(0L);

            SentimentBucket sb = parseSentimentBuckets(aggs, status, total, confirmed);
            long positive = sb != null ? sb.positive : 0L;
            long neutral = sb != null ? sb.neutral : 0L;
            long unconfirmed = sb != null && sb.unconfirmed != null ? sb.unconfirmed : Math.max(0L, total - confirmed);

            double sentimentCoverage = total > 0 ? round4((double) confirmed / total) : 0d;
            double tagCoverage = negative > 0 ? round4((double) kNeg / negative) : (tagged > 0 ? 1d : 0d);

            String sourceIndices = sourceIndexSignature(aggs);
            String resultVersion = sha256Short(datasetKey + "|" + normalizeStrings(skus) + "|"
                    + normalizeStrings(platforms) + "|" + from + "|" + to + "|"
                    + METRIC_CONTRACT_VERSION + "|" + total + "|" + confirmed + "|" + negative
                    + "|" + maxDocVer + "|" + sumDocVer + "|" + maxSeqNo + "|" + sumSeqNo + "|" + sourceIndices);
            String dataVersion = computeSourceDataVersion(
                    datasetKey, skus, platforms, from, to,
                    total, maxDocVer, sumDocVer, maxSeqNo, sumSeqNo, sourceIndices);

            Map<String, MetricValueView> metrics = computeMetrics(
                    status, total, confirmed, negative, kNeg, tagSpecified, tagHits, sb, reasons);
            List<DayPointView> trendPoints = includeTrend ? parseDayPoints(from, to, aggs.path("byDay")) : List.of();
            List<TagBucketView> tags = includeTags ? parseTags(aggs.path("tags")) : List.of();
            List<SkuBucketView> skuBuckets = parseSkus(aggs.path("bySku"));

            return new PeriodComputation(status, reasons, resultVersion, dataVersion,
                    total, confirmed, negative, positive, neutral, unconfirmed,
                    sentimentCoverage, tagCoverage, metrics, trendPoints, tags, skuBuckets,
                    idx.targetIndices, idx.missingIndices);
        } catch (Exception e) {
            log.warn("Analytics ES 查询失败: {}", e.getMessage());
            reasons.add("ES_QUERY_FAILED:" + e.getMessage());
            return PeriodComputation.unavailable("FAILED", reasons, idx.targetIndices, idx.missingIndices);
        } finally {
            esClient.closePit(pitId);
        }
    }

    private ObjectNode buildMetricsAggBody(String datasetKey,
                                           List<String> skus,
                                           List<String> platforms,
                                           LocalDate from,
                                           LocalDate to,
                                           List<Long> tagIds,
                                           boolean includeTrend,
                                           boolean includeTags) {
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", true);
        body.set("query", buildBaseBoolQuery(datasetKey, skus, platforms, from, to));
        ObjectNode aggs = body.putObject("aggs");

        ObjectNode confirmed = aggs.putObject("confirmed").putObject("filter").putObject("bool");
        ArrayNode should = confirmed.putArray("should");
        should.addObject().putObject("term").put("sentiment", 1);
        should.addObject().putObject("term").put("sentiment", 0);
        should.addObject().putObject("term").put("sentiment", -1);
        confirmed.put("minimum_should_match", 1);

        ObjectNode sentimentTerms = aggs.putObject("sentiment").putObject("terms");
        sentimentTerms.put("field", "sentiment");
        sentimentTerms.put("size", 5);

        aggs.putObject("negative").putObject("filter").putObject("term").put("sentiment", -1);

        ObjectNode kNeg = aggs.putObject("kNeg").putObject("filter").putObject("bool");
        ArrayNode kFilters = kNeg.putArray("filter");
        kFilters.addObject().putObject("term").put("sentiment", -1);
        ObjectNode kNested = kFilters.addObject().putObject("nested");
        kNested.put("path", "tags");
        kNested.putObject("query").putObject("term").put("tags.level", 4);

        ObjectNode taggedNested = aggs.putObject("tagged").putObject("filter").putObject("nested");
        taggedNested.put("path", "tags");
        taggedNested.putObject("query").putObject("term").put("tags.level", 4);

        if (tagIds != null && !tagIds.isEmpty()) {
            ObjectNode tagHitNested = aggs.putObject("tagHit").putObject("filter").putObject("nested");
            tagHitNested.put("path", "tags");
            tagHitNested.putObject("query").putObject("terms").set("tags.tagId", mapper.valueToTree(tagIds));
        }

        aggs.putObject("maxDocVersion").putObject("max").put("field", "docVersion");
        aggs.putObject("sumDocVersion").putObject("sum").put("field", "docVersion");
        aggs.putObject("maxSeqNo").putObject("max").put("field", "_seq_no");
        aggs.putObject("sumSeqNo").putObject("sum").put("field", "_seq_no");
        addSourceIndexAggregation(aggs);

        if (includeTrend) {
            ObjectNode byDay = aggs.putObject("byDay");
            ObjectNode histogram = byDay.putObject("date_histogram");
            histogram.put("field", "publishTime");
            histogram.put("fixed_interval", "1d");
            histogram.put("time_zone", "Asia/Shanghai");
            histogram.put("format", "yyyy-MM-dd");
            histogram.put("min_doc_count", 0);
            ObjectNode bounds = histogram.putObject("extended_bounds");
            bounds.put("min", from.toString());
            bounds.put("max", to.minusDays(1).toString());
            ObjectNode dayAggs = byDay.putObject("aggs");
            ObjectNode dayConf = dayAggs.putObject("confirmed").putObject("filter").putObject("bool");
            ArrayNode dayShould = dayConf.putArray("should");
            dayShould.addObject().putObject("term").put("sentiment", 1);
            dayShould.addObject().putObject("term").put("sentiment", 0);
            dayShould.addObject().putObject("term").put("sentiment", -1);
            dayConf.put("minimum_should_match", 1);
            dayAggs.putObject("negative").putObject("filter").putObject("term").put("sentiment", -1);
        }

        if (includeTags) {
            ObjectNode tagAggs = aggs.putObject("tags");
            tagAggs.putObject("nested").put("path", "tags");
            ObjectNode leaf = tagAggs.putObject("aggs").putObject("leaf");
            leaf.putObject("filter").putObject("term").put("tags.level", 4);
            ObjectNode byId = leaf.putObject("aggs").putObject("byId");
            ObjectNode byIdTerms = byId.putObject("terms");
            byIdTerms.put("field", "tags.tagId");
            byIdTerms.put("size", 20);
            ObjectNode byIdAggs = byId.putObject("aggs");
            byIdAggs.putObject("neg").putObject("filter").putObject("term").put("tags.polarity", "NEGATIVE");
            ObjectNode meta = byIdAggs.putObject("meta").putObject("top_hits");
            meta.put("size", 1);
            meta.putArray("_source").add("tags.tagId").add("tags.name").add("tags.path");
        }

        ObjectNode bySku = aggs.putObject("bySku");
        ObjectNode skuTerms = bySku.putObject("terms");
        skuTerms.put("field", "sku");
        skuTerms.put("size", 50);
        ObjectNode skuAggs = bySku.putObject("aggs");
        ObjectNode skuConf = skuAggs.putObject("confirmed").putObject("filter").putObject("bool");
        ArrayNode skuShould = skuConf.putArray("should");
        skuShould.addObject().putObject("term").put("sentiment", 1);
        skuShould.addObject().putObject("term").put("sentiment", 0);
        skuShould.addObject().putObject("term").put("sentiment", -1);
        skuConf.put("minimum_should_match", 1);
        skuAggs.putObject("negative").putObject("filter").putObject("term").put("sentiment", -1);
        return body;
    }

    private ObjectNode buildBaseBoolQuery(String datasetKey,
                                         List<String> skus,
                                         List<String> platforms,
                                         LocalDate from,
                                         LocalDate to) {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode filters = root.putObject("bool").putArray("filter");
        filters.addObject().putObject("term").put("deleted", false);
        if (datasetKey != null && !datasetKey.isBlank()) {
            filters.addObject().putObject("term").put("datasetKey", datasetKey);
        }
        if (skus != null && !skus.isEmpty()) {
            filters.addObject().putObject("terms").set("sku", mapper.valueToTree(skus));
        }
        if (platforms != null && !platforms.isEmpty()) {
            filters.addObject().putObject("terms").set("source", mapper.valueToTree(platforms));
        }
        long fromMs = from.atStartOfDay(ZONE).toInstant().toEpochMilli();
        long toMs = to.atStartOfDay(ZONE).toInstant().toEpochMilli();
        ObjectNode range = filters.addObject().putObject("range").putObject("publishTime");
        range.put("gte", fromMs);
        range.put("lt", toMs);
        return root;
    }

    private Map<String, MetricValueView> computeMetrics(String dataStatus,
                                                        long total,
                                                        long confirmed,
                                                        long negative,
                                                        long kNeg,
                                                        boolean tagSpecified,
                                                        long tagHits,
                                                        SentimentBucket sb,
                                                        List<String> reasons) {
        Map<String, MetricValueView> map = new LinkedHashMap<>();
        map.put("T", countMetric("T", "有效评论数", total, dataStatus, reasons));
        map.put("C", countMetric("C", "情感已确认数", confirmed, dataStatus, reasons));
        map.put("N", countMetric("N", "确认负面数", negative, dataStatus, reasons));
        map.put("K", countMetric("K", "完整标签负面数", kNeg, dataStatus, reasons));
        map.put("Q", tagSpecified
                ? countMetric("Q", "指定标签命中数", tagHits, dataStatus, reasons)
                : new MetricValueView("Q", "指定标签命中数", "COUNT", null, null, "UNKNOWN", null, null, "未指定 tagIds"));

        boolean sentimentOk = "OK".equals(dataStatus) && sb != null;
        map.put("POSITIVE", sentimentOk
                ? countMetric("POSITIVE", "正向情感数", sb.positive, "OK", reasons)
                : new MetricValueView("POSITIVE", "正向情感数", "COUNT", null, null, "UNKNOWN", null, null, "数据不完整"));
        map.put("NEUTRAL", sentimentOk
                ? countMetric("NEUTRAL", "中性情感数", sb.neutral, "OK", reasons)
                : new MetricValueView("NEUTRAL", "中性情感数", "COUNT", null, null, "UNKNOWN", null, null, "数据不完整"));
        map.put("NEGATIVE", sentimentOk
                ? countMetric("NEGATIVE", "负向情感数", sb.negative, "OK", reasons)
                : new MetricValueView("NEGATIVE", "负向情感数", "COUNT", null, null, "UNKNOWN", null, null, "数据不完整"));
        map.put("UNCONFIRMED", sentimentOk && sb.unconfirmed != null
                ? countMetric("UNCONFIRMED", "未确认情感数", sb.unconfirmed, "OK", reasons)
                : new MetricValueView("UNCONFIRMED", "未确认情感数", "COUNT", null, null, "UNKNOWN", null, null, "T/C 不完整"));

        map.put("PSI", psiMetric(dataStatus, confirmed, sb, reasons));
        map.put("N/C", ratioMetric("N/C", "确认负面率", map.get("N"), map.get("C")));
        map.put("N/T", ratioMetric("N/T", "负面占全量比", map.get("N"), map.get("T")));
        map.put("Q/K", ratioMetric("Q/K", "指定标签占完整标签负面比", map.get("Q"), map.get("K")));
        map.put("Q/N", ratioMetric("Q/N", "指定标签占确认负面比", map.get("Q"), map.get("N")));
        map.put("P/C", ratioMetric("P/C", "正面率", map.get("POSITIVE"), map.get("C")));
        return map;
    }

    private MetricValueView countMetric(String id, String name, long count, String dataStatus, List<String> reasons) {
        if ("FAILED".equals(dataStatus)) {
            return new MetricValueView(id, name, "COUNT", null, null, "FAILED", null, null, String.join(";", reasons));
        }
        if ("DATA_MISSING".equals(dataStatus)) {
            return new MetricValueView(id, name, "COUNT", null, null, "UNKNOWN", null, null, String.join(";", reasons));
        }
        String st = count == 0L ? "ZERO" : "OK";
        return new MetricValueView(id, name, "COUNT", (double) count, count, st, null, null,
                count == 0L ? "范围内确实为 0（口径完整）" : null);
    }

    private MetricValueView psiMetric(String dataStatus, long confirmed, SentimentBucket sb, List<String> reasons) {
        if ("FAILED".equals(dataStatus)) {
            return new MetricValueView("PSI", "情感指数 PSI", "INDEX", null, null, "FAILED", null, null, String.join(";", reasons));
        }
        if (!"OK".equals(dataStatus) || sb == null) {
            return new MetricValueView("PSI", "情感指数 PSI", "INDEX", null, null, "UNKNOWN", null, null, "数据不完整");
        }
        if (sb.positive + sb.neutral + sb.negative != confirmed) {
            return new MetricValueView("PSI", "情感指数 PSI", "INDEX", null, null, "UNKNOWN", null, null, "INCONSISTENT");
        }
        long sum = sb.positive + sb.negative;
        if (sum == 0L) {
            return new MetricValueView("PSI", "情感指数 PSI", "INDEX", null, null, "ZERO", sb.positive, sb.negative, "P+N=0");
        }
        double val = round2((sb.positive - sb.negative) * 100.0 / sum);
        return new MetricValueView("PSI", "情感指数 PSI", "INDEX", val, null, "OK", sb.positive, sb.negative, null);
    }

    private MetricValueView ratioMetric(String id, String name, MetricValueView num, MetricValueView den) {
        if (num == null || den == null || "FAILED".equals(num.status()) || "FAILED".equals(den.status())) {
            return new MetricValueView(id, name, "RATIO", null, null, "FAILED", null, null, "查询失败");
        }
        if (!usable(num.status()) || !usable(den.status())) {
            return new MetricValueView(id, name, "RATIO", null, null, "UNKNOWN", null, null, "分子或分母未知");
        }
        long n = num.count() == null ? 0L : num.count();
        long d = den.count() == null ? 0L : den.count();
        if (d == 0L) {
            return new MetricValueView(id, name, "RATIO", null, null, "N_A", n, d, "分母为 0（不是 0%）");
        }
        double val = round2(n * 100.0 / d);
        return new MetricValueView(id, name, "RATIO", val, null, val == 0d ? "ZERO" : "OK", n, d, null);
    }

    private PolicyVerdictView evaluateRise(PeriodComputation current, PeriodComputation prev) {
        MetricValueView curNc = current.metrics.get("N/C");
        MetricValueView prevNc = prev.metrics.get("N/C");
        if (curNc == null || prevNc == null
                || "FAILED".equals(curNc.status()) || "FAILED".equals(prevNc.status())
                || "UNKNOWN".equals(curNc.status()) || "UNKNOWN".equals(prevNc.status())
                || "N_A".equals(curNc.status()) || "N_A".equals(prevNc.status())
                || curNc.value() == null || prevNc.value() == null) {
            return new PolicyVerdictView("UNDETERMINED", null, List.of("N/C 状态不足以比较"), policyVersion);
        }
        if (prev.total < minSample || current.total < minSample) {
            return new PolicyVerdictView("UNDETERMINED", null,
                    List.of("样本量不足 minSample=" + minSample), policyVersion);
        }
        if (current.sentimentCoverage < coverageThreshold) {
            return new PolicyVerdictView("UNDETERMINED", null,
                    List.of("情感覆盖率 " + current.sentimentCoverage + " < " + coverageThreshold), policyVersion);
        }
        double delta = round2(curNc.value() - prevNc.value());
        String verdict = delta >= minDelta ? "TRUE" : "FALSE";
        return new PolicyVerdictView(verdict, delta,
                List.of(String.format(Locale.ROOT, "N/C %.2f -> %.2f (delta=%.2f, threshold=%.2f)",
                        prevNc.value(), curNc.value(), delta, minDelta)),
                policyVersion);
    }

    private SentimentBucket parseSentimentBuckets(JsonNode aggs, String status, long total, long confirmed) {
        if (!"OK".equals(status)) {
            return null;
        }
        JsonNode buckets = aggs.path("sentiment").path("buckets");
        if (!buckets.isArray()) {
            return null;
        }
        long pos = 0L, neu = 0L, neg = 0L;
        for (JsonNode b : buckets) {
            if (!b.path("key").isNumber()) continue;
            long count = b.path("doc_count").asLong(0L);
            switch (b.path("key").asInt()) {
                case 1 -> pos = count;
                case 0 -> neu = count;
                case -1 -> neg = count;
                default -> {}
            }
        }
        return new SentimentBucket(pos, neu, neg, total >= confirmed ? total - confirmed : null);
    }

    private List<DayPointView> parseDayPoints(LocalDate from, LocalDate to, JsonNode byDay) {
        Map<LocalDate, long[]> map = new LinkedHashMap<>();
        for (JsonNode b : byDay.path("buckets")) {
            long docCount = b.path("doc_count").asLong(0L);
            if (docCount <= 0L) continue;
            String ks = b.path("key_as_string").asText("");
            LocalDate day = !ks.isBlank() ? LocalDate.parse(ks)
                    : Instant.ofEpochMilli(b.path("key").asLong(0L)).atZone(ZONE).toLocalDate();
            long c = b.path("confirmed").path("doc_count").asLong(0L);
            long n = b.path("negative").path("doc_count").asLong(0L);
            map.put(day, new long[]{docCount, c, n});
        }
        List<DayPointView> list = new ArrayList<>();
        for (LocalDate d = from; d.isBefore(to); d = d.plusDays(1)) {
            long[] v = map.get(d);
            if (v == null) {
                list.add(new DayPointView(d.toString(), null, null, null, null, "NO_DATA"));
            } else {
                Double rate = v[1] > 0 ? round2(v[2] * 100.0 / v[1]) : null;
                list.add(new DayPointView(d.toString(), v[0], v[1], v[2], rate, v[1] == 0 ? "N_A" : "OK"));
            }
        }
        return list;
    }

    private List<TagBucketView> parseTags(JsonNode node) {
        List<TagBucketView> list = new ArrayList<>();
        for (JsonNode b : node.path("leaf").path("byId").path("buckets")) {
            long tagId = b.path("key").asLong(0L);
            long total = b.path("doc_count").asLong(0L);
            long neg = b.path("neg").path("doc_count").asLong(0L);
            JsonNode src = b.path("meta").path("hits").path("hits").path(0).path("_source");
            JsonNode tagNode = src.path("tags").isArray() && !src.path("tags").isEmpty() ? src.path("tags").path(0) : src;
            String name = tagNode.path("name").asText("标签-" + tagId);
            String path = tagNode.path("path").asText("");
            list.add(new TagBucketView(tagId, name, path, total, neg));
        }
        list.sort(Comparator.comparingLong(TagBucketView::negative).reversed());
        return list;
    }

    private List<SkuBucketView> parseSkus(JsonNode bySku) {
        List<SkuBucketView> list = new ArrayList<>();
        for (JsonNode b : bySku.path("buckets")) {
            String sku = b.path("key").asText("");
            if (sku.isBlank()) continue;
            list.add(new SkuBucketView(sku, b.path("doc_count").asLong(0L),
                    b.path("confirmed").path("doc_count").asLong(0L),
                    b.path("negative").path("doc_count").asLong(0L)));
        }
        return list;
    }

    private IndexResolution resolveIndices(LocalDate from, LocalDate to) {
        List<String> targets = new ArrayList<>();
        if (explicitReadIndex != null && !explicitReadIndex.isBlank()) {
            targets.add(explicitReadIndex.trim());
        } else if (!monthlyIndex) {
            targets.add(readAlias);
        } else {
            YearMonth ym = YearMonth.from(from);
            YearMonth endYm = YearMonth.from(to.minusDays(1));
            while (!ym.isAfter(endYm)) {
                String suffix = ym.format(MONTH_FMT);
                targets.add(sandbox ? indexPrefix + "-sandbox-" + suffix : indexPrefix + "-" + suffix);
                ym = ym.plusMonths(1);
            }
        }
        List<String> existing = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String idx : targets) {
            try {
                if (esClient.indexExists(idx)) {
                    existing.add(idx);
                } else {
                    missing.add(idx);
                }
            } catch (Exception e) {
                missing.add(idx);
            }
        }
        return new IndexResolution(targets, existing, missing);
    }

    private List<String> effectiveSkus(List<String> requested, ScopeRefRecord scope) {
        if (requested != null && !requested.isEmpty()) {
            return requested;
        }
        if (scope != null && !scope.allSkus()) {
            return scope.skus();
        }
        return List.of();
    }

    private static boolean usable(String status) {
        return "OK".equals(status) || "ZERO".equals(status);
    }

    private static double round2(double val) {
        return Math.round(val * 100d) / 100d;
    }

    private static double round4(double val) {
        return Math.round(val * 10000d) / 10000d;
    }

    /**
     * 计算源数据修订号（dataVersion）：
     * <ul>
     *   <li>空 {@code skus} 列表表示该数据集全盘范围，非空则去重排序归一化；</li>
     *   <li>空 {@code platforms} 列表表示不限平台（全平台范围），非空则去重排序归一化；</li>
     *   <li>同时纳入文档数、{@code docVersion} 最大值/总和以及 ES {@code _seq_no} 最大值/总和，
     *       即使发生“文档总数与最大 docVersion 均不变”的原位重标/补数修改，ES 分片序列号有助于识别变化，
     *       查询和就绪探测使用相同的生成规则。</li>
     * </ul>
     */
    public static String computeSourceDataVersion(String datasetKey,
                                                  List<String> skus,
                                                  List<String> platforms,
                                                  LocalDate from,
                                                  LocalDate to,
                                                  long count,
                                                  long maxDocVer) {
        return computeSourceDataVersion(datasetKey, skus, platforms, from, to, count, maxDocVer, 0L, 0L, 0L);
    }

    public static String computeSourceDataVersion(String datasetKey,
                                                  List<String> skus,
                                                  List<String> platforms,
                                                  LocalDate from,
                                                  LocalDate to,
                                                  long count,
                                                  long maxDocVer,
                                                  long sumDocVer,
                                                  long maxSeqNo,
                                                  long sumSeqNo) {
        return computeSourceDataVersion(datasetKey, skus, platforms, from, to,
                count, maxDocVer, sumDocVer, maxSeqNo, sumSeqNo, "");
    }

    private static String computeSourceDataVersion(String datasetKey, List<String> skus, List<String> platforms,
                                                   LocalDate from, LocalDate to, long count, long maxDocVer,
                                                   long sumDocVer, long maxSeqNo, long sumSeqNo, String sourceIndices) {
        List<String> normSkus = normalizeStrings(skus);
        List<String> normPlatforms = normalizeStrings(platforms);
        return "sdv-" + sha256Short(datasetKey + "|" + normSkus + "|" + normPlatforms
                + "|" + from + "|" + to + "|" + METRIC_CONTRACT_VERSION
                + "|" + count + "|" + maxDocVer + "|" + sumDocVer + "|" + maxSeqNo + "|" + sumSeqNo
                + "|" + sourceIndices);
    }

    private static void addSourceIndexAggregation(ObjectNode aggs) {
        aggs.putObject("sourceIndices").putObject("terms")
                .put("field", "_index").put("size", 512).putObject("order").put("_key", "asc");
    }

    private static String sourceIndexSignature(JsonNode aggs) {
        // ① 和业务聚合使用同一次检索结果。别名切换后，即使指标相同也会生成新的版本。
        JsonNode indexAgg = aggs.path("sourceIndices");
        if (indexAgg.path("sum_other_doc_count").asLong() > 0) {
            throw new IllegalStateException("命中索引超过版本聚合上限");
        }
        Map<String, Long> countsByIndex = new java.util.TreeMap<>();
        indexAgg.path("buckets").forEach(bucket ->
                countsByIndex.put(bucket.path("key").asText(), bucket.path("doc_count").asLong()));
        return countsByIndex.toString();
    }

    public static List<String> normalizeScopeList(List<String> items) {
        return normalizeStrings(items);
    }

    private static List<String> normalizeStrings(List<String> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .distinct()
                .sorted()
                .toList();
    }

    private static String sha256Short(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private record IndexResolution(List<String> targetIndices, List<String> existingIndices, List<String> missingIndices) {
    }

    private record SentimentBucket(long positive, long neutral, long negative, Long unconfirmed) {
    }

    private record PeriodComputation(
            String dataStatus,
            List<String> reasons,
            String resultVersion,
            String dataVersion,
            long total,
            long confirmed,
            long negative,
            long positive,
            long neutral,
            long unconfirmed,
            double sentimentCoverage,
            double tagCoverage,
            Map<String, MetricValueView> metrics,
            List<DayPointView> trendPoints,
            List<TagBucketView> tags,
            List<SkuBucketView> skus,
            List<String> targetIndices,
            List<String> missingIndices
    ) {
        static PeriodComputation unavailable(String status, List<String> reasons,
                                               List<String> targetIndices, List<String> missingIndices) {
            return new PeriodComputation(status, reasons, null, null, 0L, 0L, 0L, 0L, 0L, 0L,
                    0d, 0d, Map.of(), List.of(), List.of(), List.of(), targetIndices, missingIndices);
        }
    }
}
