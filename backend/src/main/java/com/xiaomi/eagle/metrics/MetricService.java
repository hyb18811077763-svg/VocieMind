package com.xiaomi.eagle.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.metrics.MetricModels.MetricComputation;
import com.xiaomi.eagle.metrics.MetricModels.MetricSnapshot;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.QueryTimeRange;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 指标服务：一次 ES 聚合拿到 T/C/N/K/Q 与趋势、平台、标签分布，Java 侧只算比率。
 *
 * <p>为什么不拆成多次请求：分子分母必须来自同一份快照。分两次查（先 T 再 N）在持续写入的
 * 索引上会出现 N > T 这种「差评率 102%」的结果，而这不是数据错，是两次查询之间的时间差。
 *
 * <p>为什么比率在 Java 算：ES 的 pipeline 聚合在分母为 0 时输出 0 或 NaN，
 * 两者都会被看板画成「差评率 0%」。这里显式返回 {@link MetricStatus#N_A}。
 */
@Slf4j
@Service
public class MetricService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final QueryService queryService;
    private final MetricsProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();

    public MetricService(QueryService queryService, MetricsProperties properties) {
        this.queryService = queryService;
        this.properties = properties;
    }

    /** 指标计算选项：请求哪些指标、标签条件、是否要趋势/分布。 */
    public record MetricRequest(List<String> metricIds, List<Long> tagIds, String granularity,
                                boolean includeTrend, boolean includeDistribution) {

        public MetricRequest {
            metricIds = metricIds == null ? List.of() : List.copyOf(metricIds);
            tagIds = tagIds == null ? List.of() : List.copyOf(tagIds);
        }

        public static MetricRequest core() {
            return new MetricRequest(List.of(), List.of(), "day", true, false);
        }

        public List<MetricContract.MetricId> resolveIds() {
            return MetricContract.parseAll(metricIds);
        }

        public boolean tagSpecified() {
            return !tagIds.isEmpty();
        }
    }

    public MetricComputation compute(QueryContext context, MetricRequest request) {
        MetricRequest effective = request == null ? MetricRequest.core() : request;
        List<MetricContract.MetricId> ids = effective.resolveIds();
        ObjectNode body = buildBody(context.scope(), effective);

        QueryService.QueryOutcome outcome = queryService.search(context, body);
        if (outcome.response() == null) {
            MetricSnapshot snapshot = MetricSnapshot.unavailable(outcome.status(), outcome.reasons(),
                    "l6-unavailable");
            return new MetricComputation(context, snapshot, ids,
                    allStatus(ids, outcome.status(), outcome.reasons()), List.of(), List.of(), List.of(),
                    List.of(), outcome.status(), outcome.reasons());
        }

        JsonNode response = outcome.response();
        JsonNode aggs = response.path("aggregations");
        long total = response.path("hits").path("total").path("value").asLong(0);
        long confirmed = aggs.path("confirmed").path("doc_count").asLong(0);
        long negative = aggs.path("negative").path("doc_count").asLong(0);
        long completeTagNegative = aggs.path("kNeg").path("doc_count").asLong(0);
        long tagged = aggs.path("tagged").path("doc_count").asLong(0);
        long tagHits = aggs.path("tagHit").path("doc_count").asLong(0);
        Long watermark = aggs.path("watermark").hasNonNull("value") ? aggs.path("watermark").get("value").asLong()
                : null;

        MetricModels.SentimentCounts sentiment = sentimentCounts(aggs, outcome.status(), total, confirmed);
        // 结果版本（指标/证据同版本）与源数据修订号（dataVersion）分开：后者供报告快照复用与重放对账。
        String resultVersion = version(context, total, confirmed, negative, sentiment);
        MetricSnapshot snapshot = new MetricSnapshot(total, confirmed, negative, completeTagNegative, tagHits,
                tagged, watermark, outcome.status(), outcome.reasons(), resultVersion,
                dataVersion(context, resultVersion));
        List<MetricModels.MetricValue> values = values(ids, snapshot, effective.tagSpecified(), sentiment);
        List<MetricModels.DayPoint> points = effective.includeTrend()
                ? points(context.scope().range(), aggs.path("byDay")) : List.of();
        List<MetricModels.PlatformBucket> platforms = effective.includeDistribution()
                ? platforms(aggs.path("platforms")) : List.of();
        List<MetricModels.TagBucket> tags = effective.includeDistribution()
                ? tags(aggs.path("tags")) : List.of();
        List<MetricModels.SkuBucket> skus = effective.includeDistribution()
                ? skus(aggs.path("bySku")) : List.of();

        return new MetricComputation(context, snapshot, ids, values, points, platforms, tags, skus,
                outcome.status(), outcome.reasons());
    }

    /** 相邻等长上一周期：同一 scope 换区间后重新算一份（索引视图按上月重解析）。 */
    public MetricComputation previous(QueryContext context, MetricRequest request) {
        QueryTimeRange previousRange = context.scope().range().previousPeriod();
        return compute(queryService.withRange(context, previousRange), request);
    }

    /** 比率口径的显示单位是百分点，保留两位。 */
    public static Double ratio(Long numerator, Long denominator) {
        if (numerator == null || denominator == null || denominator == 0L) {
            return null;
        }
        double value = numerator * 100.0 / denominator;
        return Math.round(value * 100d) / 100d;
    }

    // ------------------------------------------------------------------ DSL

    private ObjectNode buildBody(QueryScope scope, MetricRequest request) {
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", true);
        body.set("query", queryService.baseQuery(scope));
        ObjectNode aggs = body.putObject("aggs");

        ObjectNode confirmed = aggs.putObject("confirmed").putObject("filter").putObject("bool");
        ArrayNode should = confirmed.putArray("should");
        // C = 情感已确认（含已确认中性 0）：未确认指的是 sentiment 字段缺失，不是「判成中性」
        should.addObject().putObject("term").put("sentiment", 1);
        should.addObject().putObject("term").put("sentiment", 0);
        should.addObject().putObject("term").put("sentiment", -1);
        confirmed.put("minimum_should_match", 1);

        // 情感分布与 T/C/N 同一次聚合：问答与看板共用这一份分桶，不再用 C-N / T-C 推导
        ObjectNode sentiment = aggs.putObject("sentiment");
        ObjectNode sentimentTerms = sentiment.putObject("terms");
        sentimentTerms.put("field", "sentiment");
        sentimentTerms.put("size", 5);

        aggs.putObject("negative").putObject("filter").putObject("term").put("sentiment", -1);

        ObjectNode kNeg = aggs.putObject("kNeg").putObject("filter").putObject("bool");
        ArrayNode kFilters = kNeg.putArray("filter");
        kFilters.addObject().putObject("term").put("sentiment", -1);
        nested(kFilters.addObject(), "tags.level", 4);

        ObjectNode tagged = aggs.putObject("tagged").putObject("filter");
        ObjectNode taggedNested = tagged.putObject("nested");
        taggedNested.put("path", "tags");
        taggedNested.putObject("query").putObject("term").put("tags.level", 4);

        if (request.tagSpecified()) {
            ObjectNode tagHit = aggs.putObject("tagHit").putObject("filter").putObject("nested");
            tagHit.put("path", "tags");
            tagHit.putObject("query").putObject("terms").set("tags.tagId",
                    mapper.valueToTree(request.tagIds()));
        }

        ObjectNode watermark = aggs.putObject("watermark").putObject("max");
        watermark.put("field", "publishTime");

        ObjectNode byDay = aggs.putObject("byDay");
        ObjectNode histogram = byDay.putObject("date_histogram");
        histogram.put("field", "publishTime");
        histogram.put("fixed_interval", "1d");
        histogram.put("time_zone", "Asia/Shanghai");
        histogram.put("format", "yyyy-MM-dd");
        histogram.put("min_doc_count", 0);
        ObjectNode bounds = histogram.putObject("extended_bounds");
        bounds.put("min", scope.range().fromInclusive().toLocalDate().toString());
        bounds.put("max", scope.range().toExclusive().minusDays(1).toLocalDate().toString());
        ObjectNode dayAggs = byDay.putObject("aggs");
        ObjectNode dayConfirmed = dayAggs.putObject("confirmed").putObject("filter").putObject("bool");
        ArrayNode dayShould = dayConfirmed.putArray("should");
        dayShould.addObject().putObject("term").put("sentiment", 1);
        dayShould.addObject().putObject("term").put("sentiment", -1);
        dayConfirmed.put("minimum_should_match", 1);
        dayAggs.putObject("negative").putObject("filter").putObject("term").put("sentiment", -1);

        ObjectNode platformNode = aggs.putObject("platforms");
        ObjectNode platformTerms = platformNode.putObject("terms");
        platformTerms.put("field", "source");
        platformTerms.put("size", 12);
        ObjectNode platformAggs = platformNode.putObject("aggs");
        platformAggs.putObject("negative").putObject("filter").putObject("term").put("sentiment", -1);

        ObjectNode tagNode = aggs.putObject("tags");
        tagNode.putObject("nested").put("path", "tags");
        ObjectNode tagAggs = tagNode.putObject("aggs");
        ObjectNode leaf = tagAggs.putObject("leaf");
        leaf.putObject("filter").putObject("term").put("tags.level", 4);
        ObjectNode leafAggs = leaf.putObject("aggs");
        ObjectNode byId = leafAggs.putObject("byId");
        ObjectNode byIdTerms = byId.putObject("terms");
        byIdTerms.put("field", "tags.tagId");
        byIdTerms.put("size", Math.max(properties.getTagBucketLimit(), 10));
        ObjectNode byIdAggs = byId.putObject("aggs");
        byIdAggs.putObject("neg").putObject("filter").putObject("term").put("tags.polarity", "NEGATIVE");
        ObjectNode meta = byIdAggs.putObject("meta").putObject("top_hits");
        meta.put("size", 1);
        meta.putArray("_source").add("tags.tagId").add("tags.name").add("tags.path").add("tags.level");

        // sku 维度：范围本身可能是「一个系列下多个 sku」，同级对比直接读这份桶
        ObjectNode skuNode = aggs.putObject("bySku");
        ObjectNode skuTerms = skuNode.putObject("terms");
        skuTerms.put("field", "sku");
        skuTerms.put("size", 50);
        skuNode.putObject("aggs").putObject("negative").putObject("filter")
                .putObject("term").put("sentiment", -1);
        return body;
    }

    private void nested(ObjectNode parent, String field, Object value) {
        ObjectNode nested = parent.putObject("nested");
        nested.put("path", "tags");
        ObjectNode term = nested.putObject("query").putObject("term");
        term.set(field, mapper.valueToTree(value));
    }

    // ------------------------------------------------------------------ 解析

    private List<MetricModels.MetricValue> values(List<MetricContract.MetricId> ids, MetricSnapshot snapshot,
                                                  boolean tagSpecified,
                                                  MetricModels.SentimentCounts sentiment) {
        Map<MetricContract.MetricId, MetricModels.MetricValue> computed = new LinkedHashMap<>();
        for (MetricContract.MetricId id : MetricContract.MetricId.values()) {
            if (id.kind() != MetricContract.Kind.COUNT) {
                continue;
            }
            computed.put(id, countValue(id, snapshot, tagSpecified, sentiment));
        }
        // PSI 不是「一个计数 ÷ 另一个计数」：它是 (P−N)/(P+N)，单独算但共用同一份 sentiment 分桶
        computed.put(MetricContract.MetricId.PSI, psiValue(snapshot, sentiment));
        for (MetricContract.MetricId id : MetricContract.MetricId.values()) {
            if (!id.ratio()) {
                continue;
            }
            computed.put(id, ratioValue(id, computed, snapshot));
        }
        List<MetricModels.MetricValue> list = new ArrayList<>();
        for (MetricContract.MetricId id : ids) {
            list.add(computed.get(id));
        }
        return list;
    }

    private MetricModels.MetricValue countValue(MetricContract.MetricId id, MetricSnapshot snapshot,
                                                boolean tagSpecified,
                                                MetricModels.SentimentCounts sentiment) {
        if (snapshot.dataStatus() == QueryDataStatus.FAILED) {
            return MetricModels.MetricValue.failed(id, "查询失败：" + snapshot.reasons());
        }
        if (snapshot.dataStatus() == QueryDataStatus.DATA_MISSING) {
            return MetricModels.MetricValue.unknown(id, "数据缺失：" + snapshot.reasons());
        }
        if (id == MetricContract.MetricId.Q && !tagSpecified) {
            return MetricModels.MetricValue.unknown(id, "未指定 tagIds，Q 不可计算");
        }
        if (isSentiment(id)) {
            return sentimentValue(id, snapshot, sentiment);
        }
        long count = switch (id) {
            case T -> snapshot.total();
            case C -> snapshot.confirmed();
            case N -> snapshot.negative();
            case K -> snapshot.completeTagNegative();
            case Q -> snapshot.tagHits();
            default -> 0L;
        };
        MetricStatus status = count == 0 ? MetricStatus.ZERO : MetricStatus.OK;
        return new MetricModels.MetricValue(id, (double) count, count, status, null, null,
                status == MetricStatus.ZERO ? "范围内确实为 0（口径完整）" : null);
    }

    private boolean isSentiment(MetricContract.MetricId id) {
        return id == MetricContract.MetricId.POSITIVE || id == MetricContract.MetricId.NEUTRAL
                || id == MetricContract.MetricId.NEGATIVE || id == MetricContract.MetricId.UNCONFIRMED;
    }

    /**
     * 情感四项只认同一次聚合的 sentiment 分桶。
     *
     * <p>分片失败（DEGRADED）/索引缺失/聚合缺失时一律 UNKNOWN：这时候分桶只能保证「至少这么多」，
     * 拿去和 C 对账会出现 {@code POSITIVE + NEUTRAL + NEGATIVE != C} 的自相矛盾，
     * 而写 0 又会被读成「确实没有正面反馈」。
     */
    private MetricModels.MetricValue sentimentValue(MetricContract.MetricId id, MetricSnapshot snapshot,
                                                    MetricModels.SentimentCounts sentiment) {
        if (snapshot.dataStatus() != QueryDataStatus.OK) {
            return MetricModels.MetricValue.unknown(id,
                    "数据不完整（" + snapshot.dataStatus() + "）：" + snapshot.reasons());
        }
        if (sentiment == null) {
            return MetricModels.MetricValue.unknown(id, "情感分布聚合缺失（不是 0）");
        }
        Long count = switch (id) {
            case POSITIVE -> sentiment.positive();
            case NEUTRAL -> sentiment.neutral();
            case NEGATIVE -> sentiment.negative();
            case UNCONFIRMED -> sentiment.unconfirmed();
            default -> null;
        };
        if (count == null) {
            return MetricModels.MetricValue.unknown(id, "T 或 C 不可算，未确认数不可推导");
        }
        MetricStatus status = count == 0L ? MetricStatus.ZERO : MetricStatus.OK;
        return new MetricModels.MetricValue(id, (double) count, count, status, null, null,
                status == MetricStatus.ZERO ? "范围内确实为 0（口径完整）" : null);
    }

    /** 从同一次聚合的 sentiment 分桶读出正向/中性/负向；聚合缺失返回 null（≠ 0）。 */
    private MetricModels.SentimentCounts sentimentCounts(JsonNode aggs, QueryDataStatus status,
                                                         long total, long confirmed) {
        if (status != QueryDataStatus.OK) {
            return null;
        }
        JsonNode buckets = aggs.path("sentiment").path("buckets");
        if (!buckets.isArray()) {
            return null;
        }
        Long positive = null;
        Long neutral = null;
        Long negative = null;
        for (JsonNode bucket : buckets) {
            JsonNode key = bucket.path("key");
            if (!key.isNumber()) {
                continue;
            }
            long count = bucket.path("doc_count").asLong(0);
            switch (key.asInt()) {
                case 1 -> positive = count;
                case 0 -> neutral = count;
                case -1 -> negative = count;
                default -> {
                    // 其它取值不属于三分类（未来可能出现的 2/-2），不参与情感分布
                }
            }
        }
        Long unconfirmed = total >= confirmed ? total - confirmed : null;
        return new MetricModels.SentimentCounts(positive == null ? 0L : positive,
                neutral == null ? 0L : neutral, negative == null ? 0L : negative, unconfirmed);
    }

    private MetricModels.MetricValue ratioValue(MetricContract.MetricId id,
                                                Map<MetricContract.MetricId, MetricModels.MetricValue> counts,
                                                MetricSnapshot snapshot) {
        MetricModels.MetricValue numerator = counts.get(id.numerator());
        MetricModels.MetricValue denominator = counts.get(id.denominator());
        if (snapshot.dataStatus() == QueryDataStatus.FAILED
                || numerator.status() == MetricStatus.FAILED || denominator.status() == MetricStatus.FAILED) {
            return MetricModels.MetricValue.failed(id, "查询失败，比率不可计算");
        }
        if (!numerator.status().usable() || !denominator.status().usable()) {
            return MetricModels.MetricValue.unknown(id, "分子或分母未知（" + numerator.metricId().id() + "="
                    + numerator.status().code() + "，" + denominator.metricId().id() + "="
                    + denominator.status().code() + "）");
        }
        long n = numerator.count() == null ? 0L : numerator.count();
        long d = denominator.count() == null ? 0L : denominator.count();
        if (d == 0L) {
            return new MetricModels.MetricValue(id, null, null, MetricStatus.N_A, n, d,
                    "分母 " + id.denominator().id() + "=0，比率不可除（不是 0%）");
        }
        Double value = ratio(n, d);
        MetricStatus status = value != null && value == 0d ? MetricStatus.ZERO : MetricStatus.OK;
        return new MetricModels.MetricValue(id, value, null, status, n, d, null);
    }

    /**
     * 情感指数 PSI =（P − N）÷（P + N）× 100，P/N 来自与 T/C/N 同一次聚合的 sentiment 分桶。
     *
     * <p>三条边界必须分开，混成一个 0 就让看板说假话：
     * <ul>
     *   <li>{@code P + N == 0}（全中性 / 全未确认 / 无评论）→ {@link MetricStatus#ZERO} + null：
     *       分母为零，前端显示 N/A。这里用 ZERO 而不是 N_A，是因为「范围内没有可判定的正负样本」
     *       本身是一个确定的事实（口径完整），与「分母缺失、算不出来」不同；</li>
     *   <li>{@code P > 0 且 N > 0 且 P == N} → 真实 {@code 0.00}，状态 OK。绝不能因为值是 0
     *       就被当成 N/A —— 那会把「正负完全对峙」读成「没有数据」；</li>
     *   <li>分片失败 / 超时 / 索引缺失 / sentiment 聚合缺失 → {@link MetricStatus#UNKNOWN} + reason，
     *       不按可得分桶给数（那些分桶只能说「至少这么多」）。</li>
     * </ul>
     *
     * <p>与不变量 {@code P + M + N == C} 的关系：PSI 只用 P、N，中性 M 不进分子分母，
     * 因此不会与 C 对账冲突；但分桶加不回 C 时说明这批桶与 C 不是同一份数据，
     * 这时 PSI 同样不给数（{@code INCONSISTENT}）。
     */
    private MetricModels.MetricValue psiValue(MetricSnapshot snapshot,
                                              MetricModels.SentimentCounts sentiment) {
        MetricContract.MetricId id = MetricContract.MetricId.PSI;
        if (snapshot.dataStatus() == QueryDataStatus.FAILED) {
            return MetricModels.MetricValue.failed(id, "查询失败，PSI 不可计算：" + snapshot.reasons());
        }
        if (snapshot.dataStatus() != QueryDataStatus.OK) {
            return MetricModels.MetricValue.unknown(id, "数据不完整（" + snapshot.dataStatus()
                    + "）：" + snapshot.reasons() + "；PSI 不按可得分桶给数（不是 0）");
        }
        if (sentiment == null) {
            return MetricModels.MetricValue.unknown(id, "情感分布聚合缺失：P/N 不可得，PSI 不是 0");
        }
        long positive = sentiment.positive();
        long negative = sentiment.negative();
        if (sentiment.confirmedTotal() != snapshot.confirmed()) {
            return MetricModels.MetricValue.unknown(id, "INCONSISTENT：POSITIVE+NEUTRAL+NEGATIVE="
                    + sentiment.confirmedTotal() + " ≠ C=" + snapshot.confirmed()
                    + "，分桶与 C 不是同一份数据，PSI 不给数");
        }
        if (positive + negative == 0L) {
            return new MetricModels.MetricValue(id, null, null, MetricStatus.ZERO, positive, negative,
                    "P+N=0（全中性/全未确认/无评论）：PSI 分母为零，显示 N/A，不是 0%");
        }
        Double value = Metrics.psi(positive, negative);
        // 注意状态：P=N>0 得到 0.00 是真实值（OK），ZERO 在本指标里专指「分母为零」
        return new MetricModels.MetricValue(id, value, null, MetricStatus.OK, positive, negative, null);
    }

    private List<MetricModels.MetricValue> allStatus(List<MetricContract.MetricId> ids, QueryDataStatus status,
                                                     List<String> reasons) {
        List<MetricModels.MetricValue> list = new ArrayList<>();
        for (MetricContract.MetricId id : ids) {
            list.add(status == QueryDataStatus.FAILED
                    ? MetricModels.MetricValue.failed(id, "查询失败：" + reasons)
                    : MetricModels.MetricValue.unknown(id, "数据缺失：" + reasons));
        }
        return list;
    }

    private List<MetricModels.DayPoint> points(QueryTimeRange range, JsonNode byDay) {
        Map<LocalDate, long[]> buckets = new LinkedHashMap<>();
        for (JsonNode bucket : byDay.path("buckets")) {
            long docCount = bucket.path("doc_count").asLong(0);
            LocalDate date = parseDate(bucket);
            if (date == null || docCount <= 0) {
                continue;
            }
            long confirmed = bucket.path("confirmed").path("doc_count").asLong(0);
            long negative = bucket.path("negative").path("doc_count").asLong(0);
            buckets.put(date, new long[]{docCount, confirmed, negative});
        }
        List<MetricModels.DayPoint> points = new ArrayList<>();
        for (LocalDate day : range.daysList()) {
            long[] b = buckets.get(day);
            points.add(b == null
                    ? new MetricModels.DayPoint(day, null, null, null)
                    : new MetricModels.DayPoint(day, b[0], b[1], b[2]));
        }
        return points;
    }

    private LocalDate parseDate(JsonNode bucket) {
        String text = bucket.path("key_as_string").asText("");
        if (!text.isBlank()) {
            return LocalDate.parse(text);
        }
        JsonNode key = bucket.path("key");
        if (key.isNumber()) {
            return Instant.ofEpochMilli(key.asLong()).atZone(ZONE).toLocalDate();
        }
        return null;
    }

    private List<MetricModels.PlatformBucket> platforms(JsonNode node) {
        List<MetricModels.PlatformBucket> list = new ArrayList<>();
        for (JsonNode bucket : node.path("buckets")) {
            String platform = bucket.path("key").asText("");
            if (platform.isBlank()) {
                continue;
            }
            list.add(new MetricModels.PlatformBucket(platform, bucket.path("doc_count").asLong(0),
                    bucket.path("negative").path("doc_count").asLong(0)));
        }
        list.sort(Comparator.comparingLong(MetricModels.PlatformBucket::total).reversed());
        return list;
    }

    private List<MetricModels.TagBucket> tags(JsonNode node) {
        List<MetricModels.TagBucket> list = new ArrayList<>();
        for (JsonNode bucket : node.path("leaf").path("byId").path("buckets")) {
            long tagId = bucket.path("key").asLong(0);
            long total = bucket.path("doc_count").asLong(0);
            long negative = bucket.path("neg").path("doc_count").asLong(0);
            JsonNode source = bucket.path("meta").path("hits").path("hits").path(0).path("_source");
            // top_hits 的 _source 可能是 {"tags":[...]} 也可能是扁平的标签字段，两种都认
            JsonNode tag;
            if (source.path("tags").isArray() && !source.path("tags").isEmpty()) {
                tag = source.path("tags").path(0);
            } else if (source.path("tags").isObject()) {
                tag = source.path("tags");
            } else {
                tag = source;
            }
            list.add(new MetricModels.TagBucket(tagId, tag.path("name").asText(""),
                    tag.path("path").asText(""), total, negative));
        }
        list.sort(Comparator.comparingLong(MetricModels.TagBucket::negative).reversed());
        return list;
    }

    private List<MetricModels.SkuBucket> skus(JsonNode node) {
        List<MetricModels.SkuBucket> list = new ArrayList<>();
        for (JsonNode bucket : node.path("buckets")) {
            String sku = bucket.path("key").asText("");
            if (sku.isBlank()) {
                continue;
            }
            list.add(new MetricModels.SkuBucket(sku, bucket.path("doc_count").asLong(0),
                    bucket.path("negative").path("doc_count").asLong(0)));
        }
        list.sort(Comparator.comparingLong(MetricModels.SkuBucket::total).reversed());
        return list;
    }

    /**
     * 源数据修订号：范围 + 索引视图 + 结果版本。数据重灌/补数后即使总数不变，结果版本变化也会体现，
     * 供按需报告快照复用与发布前二次对账。
     */
    private String dataVersion(QueryContext context, String resultVersion) {
        return "sdv-" + Integer.toHexString(Objects.hash(context.scope().describe(), resultVersion));
    }

    /** 结果版本：范围 + 索引视图 + 计数指纹（含情感四项，分布变了版本就变）。证据与指标共用同一版本号。 */
    private String version(QueryContext context, long total, long confirmed, long negative,
                           MetricModels.SentimentCounts sentiment) {
        int hash = Objects.hash(context.scope().datasetKey(), context.scope().skus(),
                context.scope().platforms(), context.scope().range().fromInclusive(),
                context.scope().range().toExclusive(), context.searchView().targets(), total, confirmed, negative,
                sentiment == null ? null : sentiment.positive(),
                sentiment == null ? null : sentiment.neutral(),
                sentiment == null ? null : sentiment.unconfirmed());
        return "l6-" + String.format("%08x", hash);
    }
}
