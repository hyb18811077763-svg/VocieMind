package com.xiaomi.eagle.search.es;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 评论索引网关：建索引、切别名、批量写、查询、健康检查。
 *
 * <p>写入统一带 {@code version_type=external_gte}：同一条评论只有更新的版本能覆盖，
 * 迟到的旧消息会被 ES 拒绝（不算失败，见 {@link BulkResult#stale()}），
 * 因此重复导入、消息重投都不会重复计数或回退数据。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "eagle.search.es.enabled", havingValue = "true")
public class ReviewIndexGateway {

    private final RestClient client;
    private final EsProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();

    public ReviewIndexGateway(RestClient reviewSearchRestClient, EsProperties properties) {
        this.client = reviewSearchRestClient;
        this.properties = properties;
    }

    public String alias() {
        return properties.getAlias();
    }

    public String index() {
        return properties.getIndex();
    }

    /** 批量写入结果：成功数、真失败数、被拒的旧版本数、错误明细。 */
    public record BulkResult(int indexed, int failed, int stale, List<String> errors, long tookMs) {
    }

    /** 查询契约的索引健康：索引是否存在、文档量、可见水位与错误。 */
    public record IndexHealth(boolean ok, String index, String alias, long docCount, String watermark,
                              String error) {
        public static IndexHealth down(String index, String alias, String error) {
            return new IndexHealth(false, index, alias, 0L, null, error);
        }
    }

    /**
     * 删除物理索引与指向它的别名（只给隔离测试索引用）。
     *
     * <p>真实 ES 上的集成测试如果复用上一次运行的索引，{@code external_gte} 会把这次的
     * 低版本写入当成迟到消息拒绝，每次重跑都会少几条文档。
     */
    public void deleteIndexForTest(String physicalIndex) throws IOException {
        Request del = new Request("DELETE", "/" + physicalIndex);
        del.addParameter("ignore_unavailable", "true");
        try {
            client.performRequest(del);
            log.info("ES 测试索引已删除 index={}", physicalIndex);
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() != 404) {
                throw e;
            }
        }
    }

    /** 建索引（已存在则跳过）并确保别名指向它。 */
    public synchronized void ensureIndex() throws IOException {
        ensureIndex(properties.getIndex(), true);
    }

    public void ensureIndex(String physicalIndex, boolean pointAlias) throws IOException {
        boolean exists = head("/" + physicalIndex);
        if (!exists) {
            Request create = new Request("PUT", "/" + physicalIndex);
            create.setJsonEntity(mappingJson().toString());
            try {
                client.performRequest(create);
                log.info("ES 索引已创建 index={} schema={}", physicalIndex, properties.getSchemaVersion());
            } catch (ResponseException e) {
                if (!e.getMessage().contains("resource_already_exists_exception")) {
                    throw e;
                }
            }
        }
        if (pointAlias) {
            switchAlias(physicalIndex);
        }
    }

    /** 原子切换读写别名到指定索引（重建时先建新索引、回填校验通过再切）。 */
    public void switchAlias(String physicalIndex) throws IOException {
        ObjectNode payload = mapper.createObjectNode();
        ArrayNode actions = payload.putArray("actions");
        List<String> current = aliasIndices();
        for (String existing : current) {
            if (!existing.equals(physicalIndex)) {
                actions.addObject().putObject("remove").put("index", existing).put("alias", properties.getAlias());
            }
        }
        actions.addObject().putObject("add").put("index", physicalIndex).put("alias", properties.getAlias())
                .put("is_write_index", true);
        Request request = new Request("POST", "/_aliases");
        request.setJsonEntity(payload.toString());
        client.performRequest(request);
        log.info("ES 别名已指向={} alias={}", physicalIndex, properties.getAlias());
    }

    public List<String> aliasIndices() throws IOException {
        ObjectNode body = mapper.createObjectNode();
        Request request = new Request("GET", "/_alias/" + properties.getAlias());
        try {
            JsonNode node = perform(request);
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            return names;
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return List.of();
            }
            throw e;
        }
    }

    public BulkResult bulkUpsert(List<ReviewDocument> documents) throws IOException {
        return bulk(documents, false);
    }

    public BulkResult bulkDelete(List<ReviewDocument> tombstones) throws IOException {
        return bulk(tombstones, true);
    }

    private BulkResult bulk(List<ReviewDocument> documents, boolean delete) throws IOException {
        long started = System.currentTimeMillis();
        if (documents.isEmpty()) {
            return new BulkResult(0, 0, 0, List.of(), 0);
        }
        StringBuilder body = new StringBuilder();
        for (ReviewDocument doc : documents) {
            ObjectNode action = mapper.createObjectNode();
            action.putObject(delete ? "delete" : "index")
                    .put("_index", properties.getIndex())
                    .put("_id", String.valueOf(doc.commentId()))
                    .put("version", doc.docVersion())
                    .put("version_type", "external_gte");
            body.append(mapper.writeValueAsString(action)).append('\n');
            if (!delete) {
                body.append(mapper.writeValueAsString(doc.toSource())).append('\n');
            }
        }
        Request request = new Request("POST", "/_bulk");
        request.setJsonEntity(body.toString());
        request.addParameter("refresh", properties.isRefreshAfterWrite() ? "true" : "false");
        JsonNode response = perform(request);

        int indexed = 0;
        int failed = 0;
        int stale = 0;
        List<String> errors = new ArrayList<>();
        for (JsonNode item : response.path("items")) {
            JsonNode result = item.has("index") ? item.get("index") : item.path("delete");
            int status = result.path("status").asInt(0);
            if (status >= 200 && status < 300) {
                indexed++;
            } else if (status == 409) {
                stale++;
            } else {
                failed++;
                if (errors.size() < 5) {
                    errors.add(result.path("_id").asText() + " -> " + status + " "
                            + result.path("error").path("type").asText(result.path("error").asText("")));
                }
            }
        }
        long took = response.path("took").asLong(System.currentTimeMillis() - started);
        return new BulkResult(indexed, failed, stale, errors, took);
    }

    public void refresh() throws IOException {
        client.performRequest(new Request("POST", "/" + properties.getAlias() + "/_refresh"));
    }

    /** 刷新失败只记日志：测试与运维脚本不希望因为 refresh 把主流程判失败。 */
    public void refreshQuietly() {
        try {
            refresh();
        } catch (IOException e) {
            log.debug("refresh 失败：{}", e.getMessage());
        }
    }

    /** 按评论 ID 取文档（详情链路），不存在返回 {@code {"found":false}}。 */
    public JsonNode getDocument(String commentId) throws IOException {
        try {
            return perform(new Request("GET", "/" + properties.getAlias() + "/_doc/" + commentId));
        } catch (ResponseException e) {
            // 404 = 文档不存在（删除/未同步），不是「索引不可用」
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                ObjectNode missing = mapper.createObjectNode();
                missing.put("found", false);
                return missing;
            }
            throw e;
        }
    }

    public JsonNode search(ObjectNode body) throws IOException {
        return search(properties.getAlias(), body);
    }

    public JsonNode search(String indexOrAlias, ObjectNode body) throws IOException {
        Request request = new Request("POST", "/" + indexOrAlias + "/_search");
        request.setJsonEntity(body.toString());
        return perform(request);
    }

    public long count(String indexOrAlias, ObjectNode query) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        if (query != null) {
            body.set("query", query);
        }
        Request request = new Request("POST", "/" + indexOrAlias + "/_count");
        request.setJsonEntity(body.toString());
        return perform(request).path("count").asLong(0);
    }

    /** 索引健康：集群可达、索引存在、文档量、可见的最大发布时间（作为水位）。 */
    public IndexHealth health() {
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("size", 0);
            ObjectNode aggs = body.putObject("aggs");
            aggs.putObject("watermark").putObject("max").put("field", "publishTime");
            // filter 聚合的参数本身就是查询对象：{"alive":{"filter":{"term":{"deleted":false}}}}
            ObjectNode aliveQuery = mapper.createObjectNode();   // 保留根节点，别用 putObject 的返回值
            aliveQuery.putObject("term").put("deleted", false);
            aggs.putObject("alive").set("filter", aliveQuery);
            JsonNode response = search(body);
            long total = response.path("hits").path("total").path("value").asLong(0);
            JsonNode watermark = response.path("aggregations").path("watermark");
            // 水位统一按上海时间展示，和页面、日报口径一致（ES 里存的是 epoch millis）
            String value = null;
            if (watermark.hasNonNull("value")) {
                value = java.time.LocalDateTime.ofInstant(
                        java.time.Instant.ofEpochMilli(watermark.get("value").asLong()),
                        ZoneId.of("Asia/Shanghai")).toString();
            }
            return new IndexHealth(true, properties.getIndex(), properties.getAlias(), total, value, null);
        } catch (Exception e) {
            return IndexHealth.down(properties.getIndex(), properties.getAlias(), e.getMessage());
        }
    }

    private boolean head(String path) throws IOException {
        Request request = new Request("HEAD", path);
        Response response = client.performRequest(request);
        int status = response.getStatusLine().getStatusCode();
        return status == 200;
    }

    private JsonNode perform(Request request) throws IOException {
        Response response = client.performRequest(request);
        String text = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        return text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text);
    }

    private ObjectNode mappingJson() {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode settings = root.putObject("settings");
        settings.put("number_of_shards", 1);
        settings.put("number_of_replicas", 0);
        settings.put("refresh_interval", "1s");

        ObjectNode mappings = root.putObject("mappings");
        mappings.put("dynamic", "strict");
        ObjectNode props = mappings.putObject("properties");
        keyword(props, "platformCommentId");
        keyword(props, "datasetKey");
        keyword(props, "batchNo");
        keyword(props, "industry");
        props.putObject("simulated").put("type", "boolean");
        keyword(props, "sku");
        for (String numeric : List.of("commentId", "productId", "brandId", "categoryId", "channelId")) {
            props.putObject(numeric).put("type", "long");
        }
        keyword(props, "moduleName");
        keyword(props, "source");
        props.putObject("sentiment").put("type", "integer");
        keyword(props, "sentimentLabel");
        props.putObject("score").put("type", "integer");
        props.putObject("publishTime").put("type", "date");
        keyword(props, "bizDate");
        ObjectNode content = props.putObject("content");
        content.put("type", "text");
        content.put("analyzer", "standard");
        content.putObject("fields").putObject("keyword").put("type", "keyword").put("ignore_above", 512);
        props.putObject("appended").put("type", "boolean");
        props.putObject("deleted").put("type", "boolean");
        props.putObject("docVersion").put("type", "long");

        ObjectNode tags = props.putObject("tags");
        tags.put("type", "nested");
        ObjectNode tagProps = tags.putObject("properties");
        tagProps.putObject("tagId").put("type", "long");
        keyword(tagProps, "name");
        tagProps.putObject("level").put("type", "integer");
        keyword(tagProps, "polarity");
        keyword(tagProps, "path");

        ObjectNode meta = mappings.putObject("_meta");
        meta.put("application", "eagle-mvp");
        meta.put("schemaVersion", properties.getSchemaVersion());
        meta.put("indexVersion", properties.getIndex());
        return root;
    }

    private void keyword(ObjectNode props, String name) {
        props.putObject(name).put("type", "keyword");
    }

    /** 便于测试与诊断：返回文档数（含已删除墓碑）。 */
    public long rawCount() throws IOException {
        return count(properties.getAlias(), null);
    }

    /** 供健康检查与对账使用的集群信息。 */
    public Map<String, Object> clusterInfo() throws IOException {
        JsonNode node = perform(new Request("GET", "/"));
        return Map.of("cluster", node.path("cluster_name").asText(""),
                "version", node.path("version").path("number").asText(""));
    }
}
