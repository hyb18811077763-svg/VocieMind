package com.xiaomi.eagle.search.es;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 读链路的 ES 实现：搜索、详情、概览、趋势、排行、标签分布。
 *
 * <p>查询口径与关系库一致：数据集/商品/品类/渠道/标签为精确过滤，日期按业务日期（Asia/Shanghai）
 * 左闭右开，评论总量按文档去重计数，差评率 = 负面 / 总量，PSI 沿用 {@link Metrics#psi}。
 *
 * <p>ES 查询失败一律抛 {@link SearchUnavailableException}：超时/断连不能当成「零条」，
 * 否则会生成一份「今天没有差评」的报告。调用方据此回到等待或直接报错。
 */
@Slf4j
@Component
public class EsReviewSearchPort {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_AGG_BUCKETS = 500;

    private final EsProperties properties;
    private final ObjectProvider<ReviewIndexGateway> gatewayProvider;
    private final TagRepository tagRepository;
    private final CategoryRepository categoryRepository;
    private final ProductRepository productRepository;
    private final BrandRepository brandRepository;
    private final ChannelRepository channelRepository;
    private final ObjectMapper mapper = new ObjectMapper();

    public EsReviewSearchPort(EsProperties properties,
                              ObjectProvider<ReviewIndexGateway> gatewayProvider,
                              TagRepository tagRepository,
                              CategoryRepository categoryRepository,
                              ProductRepository productRepository,
                              BrandRepository brandRepository,
                              ChannelRepository channelRepository) {
        this.properties = properties;
        this.gatewayProvider = gatewayProvider;
        this.tagRepository = tagRepository;
        this.categoryRepository = categoryRepository;
        this.productRepository = productRepository;
        this.brandRepository = brandRepository;
        this.channelRepository = channelRepository;
        DatasetScope.configure(properties.getDefaultDatasetKey());
    }

    /** ES 查询不可用（未开启、连不上、超时）。调用方应等待或失败，不能按零条处理。 */
    public static class SearchUnavailableException extends RuntimeException {
        public SearchUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 当前读取来源是否已经切到 ES。 */
    public boolean active() {
        return active(ReviewReadScope.current());
    }

    public boolean active(ReviewReadScope.Source source) {
        if (!properties.isEnabled() || gateway() == null || source == null) {
            return false;
        }
        EsProperties.Read read = properties.getRead();
        return switch (source) {
            case SEARCH -> read.isSearch();
            case STATISTICS -> read.isStatistics();
            case AI -> read.isAi();
            case REPORT -> read.isReport();
            case WARNING -> read.isWarning();
        };
    }

    public ReviewIndexGateway.IndexHealth health() {
        ReviewIndexGateway gateway = gateway();
        return gateway == null ? ReviewIndexGateway.IndexHealth.down(properties.getIndex(),
                properties.getAlias(), "ES 未启用") : gateway.health();
    }

    // ------------------------------------------------------------------ 搜索

    /** 口碑搜索：总数 / 情感分布 / 命中评论，一次请求取回。 */
    public ViewModels.SearchResult search(String keyword, MetricQuery query, int page, int size) {
        ReviewIndexGateway gateway = require();
        int from = Math.max(page - 1, 0) * Math.max(size, 1);
        ObjectNode body = mapper.createObjectNode();
        body.put("from", from);
        body.put("size", Math.min(Math.max(size, 1), 200));
        body.put("track_total_hits", true);
        body.set("query", boolQuery(query, keyword));
        body.putArray("sort").addObject().putObject("publishTime").put("order", "desc");
        body.withArray("sort").addObject().putObject("commentId").put("order", "desc");
        ObjectNode sentiments = body.putObject("aggs").putObject("sentiments");
        sentiments.putObject("terms").put("field", "sentiment").put("size", 3);

        JsonNode response = execute(gateway, body);
        List<ReviewDocument> docs = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            docs.add(fromSource(hit.path("_source")));
        }
        Map<Integer, Long> counts = sentimentCounts(response.path("aggregations").path("sentiments"));
        long good = counts.getOrDefault(1, 0L);
        long mid = counts.getOrDefault(0, 0L);
        long bad = counts.getOrDefault(-1, 0L);
        List<ViewModels.CommentView> views = docs.stream().map(this::toView).toList();
        return ViewModels.SearchResult.builder()
                .total(response.path("hits").path("total").path("value").asLong(0))
                .goodCount(good)
                .midCount(mid)
                .badCount(bad)
                .psi(Metrics.psi(good, bad))
                .records(views)
                .build();
    }

    /** 评论明细分页（与搜索同一套过滤和排序）。 */
    public PageResult<ViewModels.CommentView> page(MetricQuery query, String keyword, int page, int size) {
        ReviewIndexGateway gateway = require();
        int safeSize = Math.min(Math.max(size, 1), 200);
        ObjectNode body = mapper.createObjectNode();
        body.put("from", Math.max(page - 1, 0) * safeSize);
        body.put("size", safeSize);
        body.put("track_total_hits", true);
        body.set("query", boolQuery(query, keyword));
        body.putArray("sort").addObject().putObject("publishTime").put("order", "desc");
        body.withArray("sort").addObject().putObject("commentId").put("order", "desc");

        JsonNode response = execute(gateway, body);
        List<ViewModels.CommentView> records = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            records.add(toView(fromSource(hit.path("_source"))));
        }
        return PageResult.of(records, response.path("hits").path("total").path("value").asLong(0),
                Math.max(page, 1), safeSize);
    }

    /** 导出：同一过滤条件取全量（按发布时间倒序），分批取避免一次拉爆内存。 */
    public List<ViewModels.CommentView> exportAll(MetricQuery query, String keyword, int maxRows) {
        ReviewIndexGateway gateway = require();
        List<ViewModels.CommentView> out = new ArrayList<>();
        int batch = 500;
        for (int from = 0; from < maxRows; from += batch) {
            ObjectNode body = mapper.createObjectNode();
            body.put("from", from);
            body.put("size", Math.min(batch, maxRows - from));
            body.set("query", boolQuery(query, keyword));
            body.putArray("sort").addObject().putObject("publishTime").put("order", "desc");
            body.withArray("sort").addObject().putObject("commentId").put("order", "desc");
            JsonNode response = execute(gateway, body);
            JsonNode hits = response.path("hits").path("hits");
            if (!hits.isArray() || hits.isEmpty()) {
                break;
            }
            for (JsonNode hit : hits) {
                out.add(toView(fromSource(hit.path("_source"))));
            }
            if (hits.size() < batch) {
                break;
            }
        }
        return out;
    }

    public Optional<ViewModels.CommentView> detail(long commentId) {
        return detail(commentId, null);
    }

    /** 详情同样受数据集约束：跨数据集拿到的 id 不应被另一套口径读出内容。 */
    public Optional<ViewModels.CommentView> detail(long commentId, String datasetKey) {
        ReviewIndexGateway gateway = require();
        String expected = DatasetScope.resolve(datasetKey, properties.getDefaultDatasetKey());
        try {
            JsonNode node = gateway.getDocument(String.valueOf(commentId));
            if (!node.path("found").asBoolean(false)) {
                return Optional.empty();
            }
            ReviewDocument doc = fromSource(node.path("_source"));
            if (doc.deleted() || (doc.datasetKey() != null && !doc.datasetKey().equals(expected))) {
                return Optional.empty();
            }
            return Optional.of(toView(doc));
        } catch (IOException e) {
            throw new SearchUnavailableException("ES 详情查询失败：" + commentId, e);
        }
    }

    // ------------------------------------------------------------------ 统计

    /** 概览：与关系库同口径，含追评数、行业均值（同窗口 PSI）与环比。 */
    public ViewModels.Overview overview(MetricQuery query) {
        ReviewIndexGateway gateway = require();
        ObjectNode body = metricBody(query, "sentiments", "append", "skus");
        JsonNode response = execute(gateway, body);
        Map<Integer, Long> counts = sentimentCounts(response.path("aggregations").path("sentiments"));
        long good = counts.getOrDefault(1, 0L);
        long mid = counts.getOrDefault(0, 0L);
        long bad = counts.getOrDefault(-1, 0L);
        long total = good + mid + bad;
        long append = response.path("aggregations").path("append").path("doc_count").asLong(0);
        Double psi = Metrics.psi(good, bad);

        Double prevPsi = null;
        Double psiChange = null;
        Double volumeChange = null;
        MetricQuery prev = shift(query, query == null || query.getCompareWindows() == null
                ? 1 : query.getCompareWindows());
        if (prev != null) {
            JsonNode prevResponse = execute(gateway, metricBody(prev, "sentiments"));
            Map<Integer, Long> pc = sentimentCounts(prevResponse.path("aggregations").path("sentiments"));
            long pg = pc.getOrDefault(1, 0L);
            long pb = pc.getOrDefault(-1, 0L);
            long pTotal = pc.getOrDefault(1, 0L) + pc.getOrDefault(0, 0L) + pc.getOrDefault(-1, 0L);
            prevPsi = Metrics.psi(pg, pb);
            if (psi != null && prevPsi != null) {
                psiChange = Metrics.scale2(psi - prevPsi);
            }
            if (pTotal > 0) {
                volumeChange = Metrics.rate(total - pTotal, pTotal);
            }
        }

        return ViewModels.Overview.builder()
                .totalComments(total)
                .goodCount(good)
                .midCount(mid)
                .badCount(bad)
                .psi(psi)
                .goodRate(Metrics.rate(good, total))
                .badRate(Metrics.rate(bad, total))
                .appendCount(append)
                .industryAvgPsi(psi)
                .prevPsi(prevPsi)
                .psiChange(psiChange)
                .volumeChange(volumeChange)
                .build();
    }

    /** 趋势：按业务日期聚合后在 Java 侧归并成日/周/月，与关系库的 key 规则一致。 */
    public List<ViewModels.TrendPoint> trend(MetricQuery query) {
        ReviewIndexGateway gateway = require();
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", false);
        body.set("query", boolQuery(query, null));
        ObjectNode aggs = body.putObject("aggs");
        ObjectNode byDay = aggs.putObject("byDay").putObject("terms");
        byDay.put("field", "bizDate");
        byDay.put("size", 1200);
        byDay.putObject("order").put("_key", "asc");
        ObjectNode dayAggs = aggs.path("byDay") instanceof ObjectNode ? (ObjectNode) aggs.get("byDay") : null;
        if (dayAggs != null) {
            dayAggs.putObject("aggs").putObject("sentiments").putObject("terms").put("field", "sentiment").put("size", 3);
        }

        JsonNode response = execute(gateway, body);
        String period = query == null || query.getPeriod() == null ? "day" : query.getPeriod();
        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (JsonNode bucket : response.path("aggregations").path("byDay").path("buckets")) {
            String day = bucket.path("key").asText();
            if (day.isBlank()) {
                continue;
            }
            String key = periodKey(LocalDate.parse(day), period);
            long[] b = buckets.computeIfAbsent(key, k -> new long[3]);
            for (JsonNode s : bucket.path("sentiments").path("buckets")) {
                int sentiment = s.path("key").asInt(0);
                long count = s.path("doc_count").asLong(0);
                if (sentiment > 0) {
                    b[0] += count;
                } else if (sentiment < 0) {
                    b[2] += count;
                } else {
                    b[1] += count;
                }
            }
        }

        List<String> keys = fillTrendKeys(query, period, buckets);
        List<ViewModels.TrendPoint> points = new ArrayList<>();
        for (String key : keys) {
            long[] b = buckets.getOrDefault(key, new long[3]);
            long total = b[0] + b[1] + b[2];
            points.add(ViewModels.TrendPoint.builder()
                    .period(key)
                    .goodCount(b[0])
                    .midCount(b[1])
                    .badCount(b[2])
                    .total(total)
                    .psi(Metrics.psi(b[0], b[2]))
                    .goodRate(Metrics.rate(b[0], total))
                    .badRate(Metrics.rate(b[2], total))
                    .build());
        }
        return points;
    }

    /** 商品排行：按评论量倒序，PSI/差评率同关系库口径。 */
    public List<ViewModels.RankItem> skuRanking(MetricQuery query, int limit) {
        ReviewIndexGateway gateway = require();
        ObjectNode body = metricBody(query, "skus");
        ObjectNode skus = (ObjectNode) body.path("aggs").path("skus");
        ((ObjectNode) skus.path("terms")).put("size", Math.max(limit, 1) * 4);
        JsonNode response = execute(gateway, body);
        List<ViewModels.RankItem> items = new ArrayList<>();
        for (JsonNode bucket : response.path("aggregations").path("skus").path("buckets")) {
            String sku = bucket.path("key").asText(null);
            if (sku == null || sku.isBlank()) {
                continue;
            }
            Map<Integer, Long> counts = sentimentCounts(bucket.path("sentiments"));
            long good = counts.getOrDefault(1, 0L);
            long mid = counts.getOrDefault(0, 0L);
            long bad = counts.getOrDefault(-1, 0L);
            long total = good + mid + bad;
            items.add(ViewModels.RankItem.builder()
                    .name(sku)
                    .code(sku)
                    .total(total)
                    .goodCount(good)
                    .midCount(mid)
                    .badCount(bad)
                    .psi(Metrics.psi(good, bad))
                    .goodRate(Metrics.rate(good, total))
                    .badRate(Metrics.rate(bad, total))
                    .build());
        }
        // 与关系库口径一致：商品排行按 PSI 倒序（不要改成按总量排）
        items.sort(Comparator.comparing(ViewModels.RankItem::getPsi,
                Comparator.nullsLast(Comparator.reverseOrder())));
        List<ViewModels.RankItem> top = items.size() > limit ? items.subList(0, limit) : items;
        for (int i = 0; i < top.size(); i++) {
            top.get(i).setRank(i + 1);
        }
        return top;
    }

    /**
     * 标签分布：只统计四级叶子标签。
     *
     * <p>占比分母 = 所有叶子标签命中的去重评论数之和（一条评论多标签会重复计入，之和可 >100%）；
     * 负向占比 = 该标签负向命中的评论数 ÷ 该标签命中的评论数。
     */
    public List<ViewModels.FocusPoint> focusPoints(MetricQuery query, int limit) {
        ReviewIndexGateway gateway = require();
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", false);
        body.set("query", boolQuery(query, null));
        ObjectNode leaf = body.putObject("aggs").putObject("tags").putObject("nested").put("path", "tags");
        ObjectNode tagsAggs = (ObjectNode) body.path("aggs").path("tags");
        ObjectNode leafFilter = tagsAggs.putObject("aggs").putObject("leaf").putObject("filter");
        leafFilter.putObject("term").put("tags.level", 4);
        ObjectNode leafAggs = (ObjectNode) tagsAggs.path("aggs").path("leaf");
        ObjectNode byId = leafAggs.putObject("aggs").putObject("byId").putObject("terms");
        byId.put("field", "tags.tagId");
        byId.put("size", Math.max(limit, 1) * 4);
        ObjectNode byIdAggs = (ObjectNode) leafAggs.path("aggs").path("byId");
        ObjectNode byIdSub = byIdAggs.putObject("aggs");
        ObjectNode meta = byIdSub.putObject("meta").putObject("top_hits");
        meta.put("size", 1);
        meta.putArray("_source").add("tags.tagId").add("tags.name").add("tags.path").add("tags.level");
        ObjectNode neg = byIdSub.putObject("neg").putObject("filter");
        neg.putObject("term").put("tags.polarity", "NEGATIVE");

        JsonNode response = execute(gateway, body);
        // 分母必须是「所有四级标签命中的去重评论数」：terms 桶只返回前 limit*4 个，
        // 漏掉 sum_other_doc_count 会让占比整体虚高（实测能到 900%+）。
        long sum = response.path("aggregations").path("tags").path("leaf").path("byId")
                .path("sum_other_doc_count").asLong(0);
        List<ViewModels.FocusPoint> list = new ArrayList<>();
        for (JsonNode bucket : response.path("aggregations").path("tags").path("leaf").path("byId").path("buckets")) {
            long count = bucket.path("doc_count").asLong(0);
            long negative = bucket.path("neg").path("doc_count").asLong(0);
            JsonNode source = bucket.path("meta").path("hits").path("hits").path(0).path("_source");
            long key = bucket.path("key").asLong(0);
            // nested 文档的 top_hits 返回的是「打平」的标签对象（tagId/name/path/level 直接在 _source 下，
            // 没有 tags 数组外壳）。一条评论可能挂多个标签，所以按 tagId 对准桶 key 取名字，取不到再退到任意四级标签。
            JsonNode tag = source;
            if (source.path("tags").isArray() && source.path("tags").size() > 0) {
                tag = mapper.createObjectNode();
                for (JsonNode candidate : source.path("tags")) {
                    if (candidate.path("level").asInt(0) == 4 && candidate.path("tagId").asLong(-1) == key) {
                        tag = candidate;
                        break;
                    }
                }
                if (tag.path("name").asText("").isEmpty()) {
                    tag = source.path("tags").path(0);
                }
            }
            list.add(ViewModels.FocusPoint.builder()
                    .tagId(bucket.path("key").asLong(0))
                    .tagName(tag.path("name").asText(""))
                    .tagPath(tag.path("path").asText(""))
                    .level(tag.path("level").asInt(4))
                    .total(count)
                    .negativeCount(negative)
                    .negativeRatio(Metrics.rate(negative, count))
                    .build());
            sum += count;
        }
        for (ViewModels.FocusPoint point : list) {
            point.setRatio(Metrics.rate(nz(point.getTotal()), sum));
        }
        list.sort(Comparator.comparing((ViewModels.FocusPoint f) -> nz(f.getTotal())).reversed());
        return list.size() > limit ? list.subList(0, limit) : list;
    }

    // ------------------------------------------------------------------ 就绪

    /** 目标窗口的条数与可见水位：日报就绪与「确认零条」用它。 */
    public Watermark window(String datasetKey, LocalDate start, LocalDate endExclusive, String sku) {
        ReviewIndexGateway gateway = require();
        MetricQuery query = new MetricQuery();
        query.setStartDate(start);
        query.setEndDate(endExclusive == null ? start : endExclusive.minusDays(1));
        query.setSku(sku);
        query.setDatasetKey(DatasetScope.resolve(datasetKey, properties.getDefaultDatasetKey()));
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", true);
        ObjectNode bool = boolQuery(query, null);
        body.set("query", bool);
        ObjectNode aggs = body.putObject("aggs");
        aggs.putObject("watermark").putObject("max").put("field", "publishTime");
        JsonNode response = execute(gateway, body);
        long count = response.path("hits").path("total").path("value").asLong(0);
        JsonNode wm = response.path("aggregations").path("watermark");
        String watermark = null;
        if (wm.hasNonNull("value")) {
            watermark = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(wm.get("value").asLong()), ZONE)
                    .toString();
        }
        return new Watermark(count, watermark, gateway.index());
    }

    public record Watermark(long count, String watermark, String indexVersion) {
    }

    // ------------------------------------------------------------------ 内部

    private ReviewIndexGateway gateway() {
        return gatewayProvider.getIfAvailable();
    }

    private ReviewIndexGateway require() {
        ReviewIndexGateway gateway = gateway();
        if (gateway == null) {
            throw new SearchUnavailableException("ES 未启用，无法从索引取数", null);
        }
        return gateway;
    }

    private JsonNode execute(ReviewIndexGateway gateway, ObjectNode body) {
        long start = System.nanoTime();
        ReviewReadScope.Source source = ReviewReadScope.current();
        // 读索引覆盖：搜索页与看板证据必须读同一份索引，否则同一范围两边总数对不上
        String target = properties.getReadIndex();
        try {
            JsonNode response = (target == null || target.isBlank())
                    ? gateway.search(body)
                    : gateway.search(target.trim(), body);
            ReviewReadScope.markEsUsed();
            log.debug("es read source={} index={} took={}ms", source, gateway.alias(),
                    (System.nanoTime() - start) / 1_000_000);
            return response;
        } catch (IOException e) {
            log.warn("ES 查询失败 index={} err={}", gateway.alias(), e.getMessage());
            throw new SearchUnavailableException("ES 查询失败：" + e.getMessage(), e);
        }
    }

    /** 过滤条件：数据集/商品/品类/渠道/标签/情感/关键词/业务日期；逻辑删除永远排除。 */
    private ObjectNode boolQuery(MetricQuery query, String keyword) {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode bool = root.putObject("bool");
        ArrayNode filters = bool.putArray("filter");
        filters.addObject().putObject("term").put("deleted", false);
        // 数据集隔离：所有查询/聚合都带 datasetKey，旧请求按配置的演示数据集兜底。
        // 少了这条，两个数据集的同名商品会被算在一起（看板条数、差评率、证据 ID 全会串）。
        filters.addObject().putObject("term").put("datasetKey",
                DatasetScope.resolve(query == null ? null : query.getDatasetKey(),
                        properties.getDefaultDatasetKey()));
        if (query != null) {
            if (query.getSku() != null && !query.getSku().isBlank()) {
                filters.addObject().putObject("term").put("sku", query.getSku());
            }
            // 批次过滤是精确匹配：导入页「查评论」只允许看到该批次的评论。
            if (query.getBatchNo() != null && !query.getBatchNo().isBlank()) {
                filters.addObject().putObject("term").put("batchNo", query.getBatchNo().trim());
            }
            addTerm(filters, "productId", query.getProductId());
            addTerm(filters, "brandId", query.getBrandId());
            addTerm(filters, "channelId", query.getChannelId());
            addTerm(filters, "sentiment", query.getSentiment());
            // 平台维度 = 索引里的 source 关键字（看板/证据都按 source 聚合，搜索页要对齐同一字段，
            // 否则从看板跳过来的平台条件在这里被忽略，总数会比抽屉多）
            List<String> platforms = splitPlatforms(query.getPlatform());
            if (platforms.size() == 1) {
                addTerm(filters, "source", platforms.get(0));
            } else if (!platforms.isEmpty()) {
                filters.addObject().putObject("terms").put("source", mapper.valueToTree(platforms));
            }
            Set<Long> categories = descendants(categoryRepository.findAll(), query.getCategoryId());
            if (categories.size() == 1) {
                addTerm(filters, "categoryId", categories.iterator().next());
            } else if (!categories.isEmpty()) {
                filters.addObject().putObject("terms").put("categoryId",
                        mapper.valueToTree(new ArrayList<>(categories)));
            }
            Set<Long> tagIds = tagDescendants(query.getTagId());
            if (!tagIds.isEmpty()) {
                ObjectNode nested = filters.addObject().putObject("nested");
                nested.put("path", "tags");
                ObjectNode inner = nested.putObject("query").putObject("bool");
                ArrayNode innerFilter = inner.putArray("filter");
                innerFilter.addObject().putObject("terms").set("tags.tagId",
                        mapper.valueToTree(new ArrayList<>(tagIds)));
            }
            if (query.getStartDate() != null || query.getEndDate() != null) {
                ObjectNode range = filters.addObject().putObject("range").putObject("bizDate");
                if (query.getStartDate() != null) {
                    range.put("gte", query.getStartDate().toString());
                }
                if (query.getEndDate() != null) {
                    range.put("lte", query.getEndDate().toString());
                }
            }
        }
        if (keyword != null && !keyword.isBlank()) {
            // 中文用 match_phrase：standard 分析器会把中文切成单字，match 默认取「或」，
            // 一句中文关键词几乎命中全量。短语要求字序连续，才和关系库的 LIKE 语义接近。
            bool.putObject("must").putObject("match_phrase").putObject("content").put("query", keyword);
        }
        return root;
    }

    private void addTerm(ArrayNode filters, String field, Object value) {
        if (value == null) {
            return;
        }
        ObjectNode term = filters.addObject().putObject("term");
        term.set(field, mapper.valueToTree(value));
    }

    /** 平台参数按逗号拆开去空：单值用 term、多值用 terms，保持与看板 platforms 一致。 */
    private List<String> splitPlatforms(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    private Set<Long> tagDescendants(Long tagId) {
        if (tagId == null) {
            return Set.of();
        }
        List<Tag> all = tagRepository.findAll();
        Set<Long> ids = new HashSet<>();
        ids.add(tagId);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Tag tag : all) {
                if (tag.getParentId() != null && ids.contains(tag.getParentId()) && ids.add(tag.getId())) {
                    grew = true;
                }
            }
        }
        return ids;
    }

    private Set<Long> descendants(List<Category> all, Long rootId) {
        if (rootId == null) {
            return Set.of();
        }
        Set<Long> ids = new HashSet<>();
        ids.add(rootId);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Category category : all) {
                if (category.getParentId() != null && ids.contains(category.getParentId()) && ids.add(category.getId())) {
                    grew = true;
                }
            }
        }
        return ids;
    }

    private ObjectNode metricBody(MetricQuery query, String... aggs) {
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", true);
        body.set("query", boolQuery(query, null));
        ObjectNode node = body.putObject("aggs");
        for (String agg : aggs) {
            switch (agg) {
                case "sentiments" -> node.putObject("sentiments").putObject("terms")
                        .put("field", "sentiment").put("size", 3);
                case "append" -> node.putObject("append").putObject("filter")
                        .putObject("term").put("appended", true);
                case "skus" -> {
                    ObjectNode skus = node.putObject("skus");
                    ObjectNode terms = skus.putObject("terms");
                    terms.put("field", "sku");
                    terms.put("size", MAX_AGG_BUCKETS);
                    skus.putObject("aggs").putObject("sentiments").putObject("terms")
                            .put("field", "sentiment").put("size", 3);
                }
                default -> {
                }
            }
        }
        return body;
    }

    private Map<Integer, Long> sentimentCounts(JsonNode agg) {
        Map<Integer, Long> counts = new HashMap<>();
        for (JsonNode bucket : agg.path("buckets")) {
            counts.put(bucket.path("key").asInt(0), bucket.path("doc_count").asLong(0));
        }
        return counts;
    }

    private ReviewDocument fromSource(JsonNode source) {
        List<ReviewDocument.TagRef> tags = new ArrayList<>();
        for (JsonNode tag : source.path("tags")) {
            tags.add(new ReviewDocument.TagRef(tag.path("tagId").asLong(0), tag.path("name").asText(""),
                    tag.path("level").asInt(4), tag.path("polarity").asText("NONE"),
                    tag.path("path").asText("")));
        }
        return new ReviewDocument(
                source.path("commentId").asLong(0),
                source.path("platformCommentId").asText(null),
                source.path("datasetKey").asText(null),
                source.path("batchNo").asText(null),
                source.path("industry").asText(null),
                source.path("simulated").asBoolean(false),
                source.path("sku").asText(null),
                source.path("productId").isNull() ? null : source.path("productId").asLong(),
                source.path("brandId").isNull() ? null : source.path("brandId").asLong(),
                source.path("categoryId").isNull() ? null : source.path("categoryId").asLong(),
                source.path("channelId").isNull() ? null : source.path("channelId").asLong(),
                source.path("moduleName").asText(null),
                source.path("source").asText(null),
                source.path("sentiment").asInt(0),
                source.path("sentimentLabel").asText("中评"),
                source.path("score").isNull() ? null : source.path("score").asInt(),
                source.path("publishTime").isNumber()
                        ? LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(source.path("publishTime").asLong()), ZONE)
                        : null,
                source.path("bizDate").isNull() ? null : LocalDate.parse(source.path("bizDate").asText()),
                source.path("content").asText(null),
                source.path("appended").asBoolean(false),
                source.path("deleted").asBoolean(false),
                source.path("docVersion").asLong(0),
                tags);
    }

    private ViewModels.CommentView toView(ReviewDocument doc) {
        List<String> tags = doc.tags().stream().map(ReviewDocument.TagRef::name)
                .filter(name -> name != null && !name.isBlank()).toList();
        return ViewModels.CommentView.builder()
                .id(doc.commentId())
                .platformCommentId(doc.platformCommentId())
                .content(doc.content())
                .score(doc.score())
                .sentiment(doc.sentiment())
                .sentimentLabel(doc.sentimentLabel())
                .sku(doc.sku())
                .productTitle(doc.productId() == null ? null
                        : productRepository.findById(doc.productId()).map(Product::getTitle).orElse(null))
                .brandName(doc.brandId() == null ? null
                        : brandRepository.findById(doc.brandId()).map(Brand::getName).orElse(null))
                .categoryName(doc.categoryId() == null ? null
                        : categoryRepository.findById(doc.categoryId()).map(Category::getName).orElse(null))
                .channelName(doc.channelId() == null ? null
                        : channelRepository.findById(doc.channelId()).map(Channel::getName).orElse(null))
                .appended(doc.appended())
                .publishTime(doc.publishTime())
                .tags(tags)
                .build();
    }

    private MetricQuery shift(MetricQuery q, int windows) {
        if (q == null || q.getStartDate() == null || q.getEndDate() == null || windows <= 0) {
            return null;
        }
        long days = ChronoUnit.DAYS.between(q.getStartDate(), q.getEndDate()) + 1;
        MetricQuery p = new MetricQuery();
        p.setCategoryId(q.getCategoryId());
        p.setBrandId(q.getBrandId());
        p.setProductId(q.getProductId());
        p.setSku(q.getSku());
        p.setChannelId(q.getChannelId());
        p.setPeriod(q.getPeriod());
        p.setPeriods(q.getPeriods());
        p.setStartDate(q.getStartDate().minusDays(days * windows));
        p.setEndDate(q.getEndDate().minusDays(days * windows));
        return p;
    }

    private String periodKey(LocalDate date, String period) {
        if ("week".equalsIgnoreCase(period)) {
            java.time.temporal.WeekFields wf = java.time.temporal.WeekFields.ISO;
            return date.get(java.time.temporal.WeekFields.ISO.weekBasedYear()) + ""
                    + "-W" + String.format("%02d", date.get(wf.weekOfWeekBasedYear()));
        }
        if ("month".equalsIgnoreCase(period)) {
            return YearMonth.from(date).toString();
        }
        return date.toString();
    }

    private List<String> fillTrendKeys(MetricQuery query, String period, Map<String, long[]> buckets) {
        if (query != null && query.getStartDate() != null && query.getEndDate() != null) {
            List<String> keys = new ArrayList<>();
            if ("month".equalsIgnoreCase(period)) {
                YearMonth start = YearMonth.from(query.getStartDate());
                YearMonth end = YearMonth.from(query.getEndDate());
                for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
                    keys.add(m.toString());
                }
            } else if ("week".equalsIgnoreCase(period)) {
                LocalDate d = query.getStartDate();
                LinkedHashSet<String> set = new LinkedHashSet<>();
                while (!d.isAfter(query.getEndDate())) {
                    set.add(periodKey(d, period));
                    d = d.plusDays(1);
                }
                keys.addAll(set);
            } else {
                LocalDate d = query.getStartDate();
                while (!d.isAfter(query.getEndDate())) {
                    keys.add(d.toString());
                    d = d.plusDays(1);
                }
            }
            return keys;
        }
        return new ArrayList<>(buckets.keySet());
    }

    private static long nz(Long value) {
        return value == null ? 0L : value;
    }
}
