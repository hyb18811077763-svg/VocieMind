package com.xiaomi.eagle.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.metrics.MetricContract;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 证据服务：指标点开后的评论列表。
 *
 * <p>三条约束：
 * <ol>
 *   <li><b>继承同一 scope</b>：数据集/sku/平台/发布时间完全复用，只追加标签与情感；</li>
 *   <li><b>返回身份与版本</b>：commentId / officialKey / resultVersion / publishTime 一起给，
 *       便于和指标数字对账；</li>
 *   <li><b>回查接口化</b>：默认直接用 ES 的 {@code _source}（一次请求拿全），
 *       需要落库字段时替换 {@link RehydratePort} 即可，不用改查询逻辑。</li>
 * </ol>
 */
@Slf4j
@Service
public class EvidenceService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final List<String> SOURCE_FIELDS = List.of(
            "commentId", "officialKey", "resultVersion", "sku", "source", "sentiment", "sentimentLabel",
            "publishTime", "content", "tags", "platformCommentId", "datasetKey");

    private final QueryService queryService;
    private final ObjectMapper mapper = new ObjectMapper();

    public EvidenceService(QueryService queryService) {
        this.queryService = queryService;
    }

    /** 回查端口：默认不启用（_source 已经够用）；需要补全标题/用户昵称时再实现它。 */
    public interface RehydratePort {
        java.util.Optional<JsonNode> findById(String datasetKey, long commentId);
    }

    public record EvidenceItem(long commentId, String officialKey, Long resultVersion, String sku,
                               String platform, String sentimentLabel, Integer sentiment,
                               LocalDateTime publishTime, String content,
                               List<JsonNode> tags, List<Long> hitTagIds) {
        public EvidenceItem {
            tags = tags == null ? List.of() : List.copyOf(tags);
            hitTagIds = hitTagIds == null ? List.of() : List.copyOf(hitTagIds);
        }
    }

    public record EvidencePage(List<EvidenceItem> items, long total, int page, int size,
                               QueryDataStatus status, List<String> reasons, String resultVersion) {
        public EvidencePage {
            items = items == null ? List.of() : List.copyOf(items);
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /**
     * 查证据。
     *
     * @param resultVersion 指标快照的版本号（保证同一次请求里指标与证据同版本）；
     *                      为 null 时按范围与总数自行生成
     */
    public EvidencePage find(QueryContext context, EvidenceCriteria criteria, String resultVersion) {
        ObjectNode query = queryService.baseQuery(context.scope());
        MetricContract.MetricId metric = null;
        if (criteria.metricId() != null && !criteria.metricId().isBlank()) {
            metric = MetricContract.parse(criteria.metricId());
        }
        Integer sentiment = criteria.sentiment() != null ? criteria.sentiment() : impliedSentiment(metric);
        query = queryService.appendSentiment(query, sentiment);
        query = queryService.appendTags(query, criteria.tagIds());
        if (metric == MetricContract.MetricId.K) {
            query = requireLeafTag(query);
        }
        if (criteria.keyword() != null && !criteria.keyword().isBlank()) {
            query = withKeyword(query, criteria.keyword().trim());
        }

        ObjectNode body = mapper.createObjectNode();
        body.put("track_total_hits", true);
        body.set("query", query);
        ArrayNode source = body.putArray("_source");
        SOURCE_FIELDS.forEach(source::add);
        ArrayNode sort = body.putArray("sort");
        sort.addObject().putObject("publishTime").put("order", "desc");
        sort.addObject().putObject("commentId").put("order", "desc");

        int page = Math.max(1, criteria.page());
        int size = Math.max(1, Math.min(criteria.size(), context.budget().pageSize()));
        QueryService.QueryPageResult result = queryService.page(context, body, page, size);

        List<EvidenceItem> items = new ArrayList<>();
        for (JsonNode hit : result.hits()) {
            items.add(toItem(hit.path("_source")));
        }
        String version = resultVersion != null ? resultVersion
                : "l6-evidence-" + String.format("%08x", Objects.hash(context.scope().describe(), result.total(),
                context.searchView().targets()));
        return new EvidencePage(items, result.total(), page, size, result.status(), result.reasons(), version);
    }

    // ------------------------------------------------------------------ 内部

    private Integer impliedSentiment(MetricContract.MetricId metric) {
        if (metric == MetricContract.MetricId.N || metric == MetricContract.MetricId.K) {
            return -1;
        }
        return null;
    }

    private ObjectNode requireLeafTag(ObjectNode query) {
        ObjectNode copy = query.deepCopy();
        ObjectNode bool = copy.path("bool").isObject() ? (ObjectNode) copy.get("bool") : copy.putObject("bool");
        ObjectNode nested = bool.withArray("filter").addObject().putObject("nested");
        nested.put("path", "tags");
        nested.putObject("query").putObject("term").put("tags.level", 4);
        return copy;
    }

    private ObjectNode withKeyword(ObjectNode query, String keyword) {
        ObjectNode copy = query.deepCopy();
        ObjectNode bool = copy.path("bool").isObject() ? (ObjectNode) copy.get("bool") : copy.putObject("bool");
        // 与旧搜索一致：中文用 match_phrase（standard 分析器按单字切，match 会命中近乎全量）
        bool.putObject("must").putObject("match_phrase").putObject("content").put("query", keyword);
        return copy;
    }

    private EvidenceItem toItem(JsonNode source) {
        List<JsonNode> tags = new ArrayList<>();
        List<Long> tagIds = new ArrayList<>();
        for (JsonNode tag : source.path("tags")) {
            tags.add(tag);
            tagIds.add(tag.path("tagId").asLong(0));
        }
        Long resultVersion = source.path("resultVersion").isNull() ? null : source.path("resultVersion").asLong();
        return new EvidenceItem(
                source.path("commentId").asLong(0),
                source.path("officialKey").asText(null),
                resultVersion,
                source.path("sku").asText(null),
                source.path("source").asText(null),
                source.path("sentimentLabel").asText(null),
                source.path("sentiment").isNull() ? null : source.path("sentiment").asInt(),
                publishTime(source.path("publishTime")),
                source.path("content").asText(null),
                tags,
                tagIds.stream().filter(id -> id != 0L).toList());
    }

    private LocalDateTime publishTime(JsonNode node) {
        if (node.isNumber()) {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(node.asLong()), ZONE);
        }
        String text = node.asText("");
        if (text.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(text);
        } catch (RuntimeException e) {
            log.debug("无法解析 publishTime={}", text);
            return null;
        }
    }
}
