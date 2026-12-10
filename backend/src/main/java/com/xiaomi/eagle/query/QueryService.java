package com.xiaomi.eagle.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricsProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 查询内核：范围 → 索引视图 → 统一 DSL → 执行 → 可信度判定。
 *
 * <p>三条硬规则：
 * <ol>
 *   <li><b>按 publishTime 月份路由</b>：跨月查询把多个月度索引拼进同一个 {@code _search}，
 *       漏拼一个月就少一整月数据；</li>
 *   <li><b>缺失索引不是 0</b>：预期月份索引不存在 → {@link QueryDataStatus#DATA_MISSING}，
 *       直接返回、不拿半份数据算比率；</li>
 *   <li><b>分片失败要降级</b>：{@code timed_out=true} 或 {@code _shards.failed>0} →
 *       {@link QueryDataStatus#DEGRADED} 并带原因（数字只能当「至少这么多」）。</li>
 * </ol>
 *
 * <p>深分页：{@code from+size} 超过预算阈值时切 PIT + {@code search_after}，
 * PIT 在 finally 里释放——异常路径也必须释放，否则集群会积累孤立 PIT 直到超时。
 */
@Slf4j
@Service
public class QueryService {

    private static final DateTimeFormatter MONTH_SUFFIX = DateTimeFormatter.ofPattern("yyyyMM");

    private final ProductService productService;
    private final QuerySearchPort searchPort;
    private final QueryProperties properties;
    private final MetricsProperties metricsProperties;
    private final ObjectMapper mapper = new ObjectMapper();

    public QueryService(ProductService productService, QuerySearchPort searchPort,
                        QueryProperties properties, MetricsProperties metricsProperties) {
        this.productService = productService;
        this.searchPort = searchPort;
        this.properties = properties;
        this.metricsProperties = metricsProperties;
    }

    public QueryProperties properties() {
        return properties;
    }

    /** 打开上下文（默认 today = 上海当天）。 */
    public QueryContext open(QueryRequest request) {
        return open(request, LocalDate.now(QueryTimeRange.ZONE));
    }

    /** 打开上下文：解析商品 + 授权数据集 + 时间范围 + 预算 + 索引视图，全部冻结。 */
    public QueryContext open(QueryRequest request, LocalDate today) {
        return openResolved(request, today).context();
    }

    /** 上下文 + 商品解析结果（返回体需要带上 matchedBy / 候选与历史标注）。 */
    public record Opened(QueryContext context, ProductResolution resolution) {
    }

    /**
     * 打开上下文：解析商品 + 授权数据集 + 时间范围 + 预算 + 索引视图，全部冻结。
     *
     * @param today 由调用方注入，便于测试「默认 7 天不含今天」
     */
    public Opened openResolved(QueryRequest request, LocalDate today) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String datasetKey = productService.requireAuthorized(request.datasetKey());
        QueryTimeRange range = request.resolveRange(today, properties);
        if (range.days() > properties.getMaxRangeDays()) {
            throw new IllegalArgumentException("查询范围 " + range.days() + " 天超过上限 "
                    + properties.getMaxRangeDays() + " 天");
        }

        // 先校验范围模式：全局与单品条件混用必须明确拒绝，不能悄悄按全局算
        request.validateScope();
        // 全部商品：由服务端解析商品全集（显式 sku 列表），不让空 sku 集合退化成 match_all
        ProductResolution resolution = request.allProducts()
                ? productService.resolveAll()
                : productService.resolve(request.productQuery());
        if (resolution.status() == ProductResolution.Status.AMBIGUOUS) {
            throw new QueryResolutionException(409, "商品歧义，请从候选里指定 sku：" + resolution.reason(),
                    resolution);
        }
        if (!resolution.resolved()) {
            throw new QueryResolutionException(404, "商品不存在：" + resolution.reason(), resolution);
        }

        QueryScope scope = new QueryScope(datasetKey, resolution.skuCodes(), platforms(request.platforms()),
                range);
        SearchView view = resolveSearchView(range);
        String requestId = request.requestId() == null || request.requestId().isBlank()
                ? UUID.randomUUID().toString() : request.requestId().trim();
        QueryContext context = new QueryContext(requestId, scope, MetricContract.VERSION,
                metricsProperties.getPolicyVersion(), QueryBudget.of(properties), view,
                LocalDateTime.now(QueryTimeRange.ZONE));
        return new Opened(context, resolution);
    }

    /** 索引视图：月度路由 + 存在性检查（不存在记进 missing，不当 0）。 */
    public SearchView resolveSearchView(QueryTimeRange range) {
        List<YearMonth> months = range.months();
        if (!properties.isMonthlyIndex()) {
            String alias = properties.effectiveReadAlias();
            List<String> targets = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            try {
                if (searchPort.indexExists(alias)) {
                    targets.add(alias);
                } else {
                    missing.add(alias);
                }
            } catch (IOException e) {
                log.warn("索引/别名存在性检查失败 alias={} err={}", alias, e.getMessage());
                missing.add(alias);
            }
            if (!missing.isEmpty()) {
                log.warn("query.index not ready prefix={} alias={} missing={}",
                        properties.effectiveIndexPrefix(), alias, missing);
            }
            return new SearchView(properties.effectiveIndexPrefix(), alias, false, months, targets, missing);
        }
        List<String> targets = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (YearMonth month : months) {
            String index = properties.effectiveIndexPrefix() + "-" + month.format(MONTH_SUFFIX);
            try {
                if (searchPort.indexExists(index)) {
                    targets.add(index);
                } else {
                    missing.add(index);
                }
            } catch (IOException e) {
                log.warn("索引存在性检查失败 index={} err={}", index, e.getMessage());
                missing.add(index);
            }
        }
        if (!missing.isEmpty()) {
            // 别名/索引缺失时给出可理解的就绪原因，而不是让上层只看到一串内部指标字段。
            log.warn("query.index not ready prefix={} alias={} missing={}",
                    properties.effectiveIndexPrefix(), properties.effectiveReadAlias(), missing);
        }
        return new SearchView(properties.effectiveIndexPrefix(), properties.effectiveReadAlias(), true,
                months, targets, missing);
    }

    /** 同范围换区间（环比用）：重新解析该区间的索引视图，不能沿用当前视图。 */
    public QueryContext withRange(QueryContext context, QueryTimeRange range) {
        return new QueryContext(context.requestId(), context.scope().withRange(range),
                context.metricContractVersion(), context.policyVersion(), context.budget(),
                resolveSearchView(range), context.openedAt());
    }

    // ------------------------------------------------------------------ DSL

    /**
     * 统一公共过滤：数据集 + 未删除 + sku 集合 + 平台集合 + publishTime 左闭右开。
     *
     * <p>所有取数（指标/趋势/证据/专题）都必须以它为根，禁止各自拼一份。
     */
    public ObjectNode baseQuery(QueryScope scope) {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode bool = root.putObject("bool");
        ArrayNode filters = bool.putArray("filter");
        filters.addObject().putObject("term").put("deleted", false);
        filters.addObject().putObject("term").put("datasetKey", scope.datasetKey());
        if (!scope.skus().isEmpty()) {
            filters.addObject().putObject("terms").set("sku", mapper.valueToTree(scope.skus()));
        }
        if (!scope.platforms().isEmpty()) {
            filters.addObject().putObject("terms").set("source", mapper.valueToTree(scope.platforms()));
        }
        ObjectNode range = filters.addObject().putObject("range").putObject("publishTime");
        range.put("gte", scope.range().startEpochMillis());
        range.put("lt", scope.range().endEpochMillis());
        range.put("format", "epoch_millis");
        return root;
    }

    /** 追加情感过滤（证据用；不改动公共过滤的语义）。 */
    public ObjectNode appendSentiment(ObjectNode query, Integer sentiment) {
        if (sentiment == null) {
            return query;
        }
        ObjectNode copy = query.deepCopy();
        ObjectNode bool = copy.path("bool").isObject() ? (ObjectNode) copy.get("bool") : copy.putObject("bool");
        bool.withArray("filter").addObject().putObject("term").put("sentiment", sentiment);
        return copy;
    }

    /** 追加标签过滤（nested，terms 命中任一即可）。 */
    public ObjectNode appendTags(ObjectNode query, List<Long> tagIds) {
        if (tagIds == null || tagIds.isEmpty()) {
            return query;
        }
        ObjectNode copy = query.deepCopy();
        ObjectNode bool = copy.path("bool").isObject() ? (ObjectNode) copy.get("bool") : copy.putObject("bool");
        ObjectNode nested = bool.withArray("filter").addObject().putObject("nested");
        nested.put("path", "tags");
        nested.putObject("query").putObject("terms").set("tags.tagId", mapper.valueToTree(tagIds));
        return copy;
    }

    // ------------------------------------------------------------------ 执行

    /** 执行一次 size:0 或明细查询，并把 ES 的健康信号翻译成数据状态。 */
    public QueryOutcome search(QueryContext context, JsonNode body) {
        SearchView view = context.searchView();
        if (!view.missingIndices().isEmpty()) {
            return QueryOutcome.missing(view.missingIndices());
        }
        if (view.targets().isEmpty()) {
            return QueryOutcome.missing(List.of(view.describe()));
        }
        try {
            JsonNode response = searchPort.search(view.targets(), body);
            return QueryOutcome.of(response, view);
        } catch (IOException | RuntimeException e) {
            log.warn("ES 查询失败 requestId={} view={} err={}", context.requestId(), view.describe(),
                    e.getMessage());
            return QueryOutcome.failed("ES 查询失败：" + e.getMessage(), view);
        }
    }

    /**
     * 分页明细：浅分页走 from/size；超过阈值切 PIT + search_after，PIT 必释放。
     *
     * <p>深分页为了拿到第 N 页必须顺序翻页（search_after 无随机跳转），
     * 因此页数越大成本越高——这是刻意保留的成本信号，不是 bug。
     */
    public QueryPageResult page(QueryContext context, ObjectNode body, int page, int size) {
        SearchView view = context.searchView();
        if (!view.missingIndices().isEmpty()) {
            return QueryPageResult.missing(view.missingIndices(), page, size);
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, context.budget().pageSize()));
        int from = (safePage - 1) * safeSize;
        if (from + safeSize <= context.budget().deepPageThreshold()) {
            return shallowPage(context, body, safePage, safeSize, from);
        }
        return deepPage(context, body, safePage, safeSize);
    }

    private QueryPageResult shallowPage(QueryContext context, ObjectNode body, int page, int size, int from) {
        ObjectNode request = body.deepCopy();
        request.put("from", from);
        request.put("size", size);
        try {
            JsonNode response = searchPort.search(context.searchView().targets(), request);
            List<JsonNode> hits = hits(response);
            long total = response.path("hits").path("total").path("value").asLong(hits.size());
            QueryOutcome health = QueryOutcome.of(response, context.searchView());
            return new QueryPageResult(hits, total, page, size, health.status(), health.reasons());
        } catch (IOException | RuntimeException e) {
            return QueryPageResult.failed("ES 分页查询失败：" + e.getMessage(), page, size);
        }
    }

    private QueryPageResult deepPage(QueryContext context, ObjectNode body, int page, int size) {
        String pit = null;
        try {
            pit = searchPort.openPit(context.searchView().targets(), context.budget().pitKeepAlive());
            ObjectNode request = body.deepCopy();
            request.remove("from");
            request.putObject("pit").put("id", pit).put("keep_alive", context.budget().pitKeepAlive());
            ensureSort(request);

            JsonNode lastSort = null;
            for (int current = 1; current < page; current++) {
                ObjectNode step = request.deepCopy();
                step.put("size", size);
                if (lastSort != null) {
                    step.set("search_after", lastSort);
                }
                JsonNode response = searchPort.search(List.of(), step);
                List<JsonNode> stepHits = hits(response);
                if (stepHits.isEmpty()) {
                    return new QueryPageResult(List.of(), 0L, page, size, QueryDataStatus.OK, List.of());
                }
                lastSort = stepHits.get(stepHits.size() - 1).path("sort").deepCopy();
            }

            ObjectNode last = request.deepCopy();
            last.put("size", size);
            if (lastSort != null) {
                last.set("search_after", lastSort);
            }
            JsonNode response = searchPort.search(List.of(), last);
            QueryOutcome health = QueryOutcome.of(response, context.searchView());
            List<JsonNode> hits = hits(response);
            long total = response.path("hits").path("total").path("value").asLong(hits.size());
            return new QueryPageResult(hits, total, page, size, health.status(), health.reasons());
        } catch (IOException | RuntimeException e) {
            log.warn("深分页失败 requestId={} page={} err={}", context.requestId(), page, e.getMessage());
            return QueryPageResult.failed("深分页查询失败：" + e.getMessage(), page, size);
        } finally {
            closePitQuietly(pit);
        }
    }

    private void closePitQuietly(String pit) {
        if (pit == null) {
            return;
        }
        try {
            searchPort.closePit(pit);
        } catch (IOException | RuntimeException e) {
            // 释放失败不能覆盖主流程结果；下一次 PIT 到期会自动清理
            log.warn("PIT 释放失败 id={} err={}", pit, e.getMessage());
        }
    }

    /** 证据回查：按文档 id 取 _source（接口化在 EvidenceService，这里给默认取数）。 */
    public JsonNode getSource(QueryContext context, long commentId) {
        SearchView view = context.searchView();
        String target = view.targets().isEmpty() ? view.readAlias() : view.targetExpression();
        try {
            return searchPort.getDocument(target, String.valueOf(commentId));
        } catch (IOException e) {
            throw new QueryUnavailableException("证据回查失败：" + commentId, e);
        }
    }

    // ------------------------------------------------------------------ 内部

    private List<JsonNode> hits(JsonNode response) {
        List<JsonNode> list = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            list.add(hit);
        }
        return list;
    }

    private void ensureSort(ObjectNode request) {
        JsonNode sort = request.get("sort");
        if (sort != null && sort.isArray() && !sort.isEmpty()) {
            return;
        }
        ArrayNode array = request.putArray("sort");
        array.addObject().putObject("publishTime").put("order", "desc");
        array.addObject().putObject("commentId").put("order", "desc");
    }

    private List<String> platforms(List<String> platforms) {
        if (platforms == null) {
            return List.of();
        }
        return platforms.stream().map(String::trim).filter(p -> !p.isEmpty()).distinct().toList();
    }

    /** 查询不可用（证据回查等旁路使用）。 */
    public static class QueryUnavailableException extends RuntimeException {
        public QueryUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 一次查询的结果 + 数据状态。response 可能为 null（缺失/失败）。 */
    public record QueryOutcome(JsonNode response, QueryDataStatus status, List<String> reasons, SearchView view) {

        public QueryOutcome {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public static QueryOutcome of(JsonNode response, SearchView view) {
            List<String> reasons = new ArrayList<>();
            boolean timedOut = response.path("timed_out").asBoolean(false);
            int failed = response.path("_shards").path("failed").asInt(0);
            if (timedOut || failed > 0) {
                if (timedOut) {
                    reasons.add("查询超时（timed_out=true）");
                }
                if (failed > 0) {
                    reasons.add("有 " + failed + " 个分片失败（_shards.failed=" + failed + "）");
                }
                reasons.add("结果不完整，只能当作「至少这么多」");
                return new QueryOutcome(response, QueryDataStatus.DEGRADED, reasons, view);
            }
            return new QueryOutcome(response, QueryDataStatus.OK, List.of(), view);
        }

        public static QueryOutcome missing(List<String> missing) {
            return new QueryOutcome(null, QueryDataStatus.DATA_MISSING,
                    List.of("预期索引不存在：" + missing + "，范围数据不完整（不按 0 处理）"), null);
        }

        public static QueryOutcome failed(String reason, SearchView view) {
            return new QueryOutcome(null, QueryDataStatus.FAILED, List.of(reason), view);
        }
    }

    /** 分页结果。 */
    public record QueryPageResult(List<JsonNode> hits, long total, int page, int size,
                                  QueryDataStatus status, List<String> reasons) {

        public QueryPageResult {
            hits = hits == null ? List.of() : List.copyOf(hits);
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public static QueryPageResult missing(List<String> missing, int page, int size) {
            return new QueryPageResult(List.of(), 0L, page, size, QueryDataStatus.DATA_MISSING,
                    List.of("预期索引不存在：" + missing + "（不按 0 处理）"));
        }

        public static QueryPageResult failed(String reason, int page, int size) {
            return new QueryPageResult(List.of(), 0L, page, size, QueryDataStatus.FAILED, List.of(reason));
        }
    }
}
