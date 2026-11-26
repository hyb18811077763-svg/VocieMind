package com.xiaomi.eagle.official.es;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.official.projection.OfficialEsDoc;
import com.xiaomi.eagle.official.projection.OfficialEsSink;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 官方通道的 ES 写入器（与旧 {@code ReviewIndexGateway} 完全隔离）。
 *
 * <p>三条硬性语义：
 * <ul>
 *   <li><b>_id 固定为 commentId</b>：详情/日报/证据 ID 依赖它（规格 C1）；</li>
 *   <li><b>{@code version_type=external}（严格，不是 external_gte）</b>：同版本重投会被 ES 拒绝成 409，
 *       这正是"重复投递无害"的实现方式；是否真成功由调用方核实版本+摘要；</li>
 *   <li><b>按文档自带月度索引写</b>：一个 _bulk 里可以跨月（补投历史数据），
 *       每条 action 自己的 _index，绝不写死单一物理索引。</li>
 * </ul>
 */
@Slf4j
@Component
public class ElasticOfficialIndexSink implements OfficialEsSink {

    private final OfficialEsClient client;
    private final ObjectMapper mapper;

    public ElasticOfficialIndexSink(OfficialEsClient client) {
        this.client = client;
        this.mapper = client.mapper();
    }

    @Override
    public void ensureIndex(String index) throws IOException {
        client.ensureIndex(index);
    }

    @Override
    public BulkResult bulk(List<OfficialEsDoc> docs) throws IOException {
        long started = System.currentTimeMillis();
        if (docs == null || docs.isEmpty()) {
            return new BulkResult(List.of(), 0L);
        }
        StringBuilder body = new StringBuilder();
        for (OfficialEsDoc doc : docs) {
            ObjectNode action = mapper.createObjectNode();
            action.putObject("index")
                    .put("_index", doc.index())
                    .put("_id", String.valueOf(doc.docId()))
                    .put("version", doc.version())
                    .put("version_type", "external");
            body.append(mapper.writeValueAsString(action)).append('\n')
                    .append(mapper.writeValueAsString(doc.source())).append('\n');
        }
        Request request = new Request("POST", "/_bulk");
        request.setJsonEntity(body.toString());
        if (client.refreshTarget() != null) {
            request.addParameter("refresh", "true");
        }
        JsonNode response = client.json(request);
        List<Item> items = new ArrayList<>();
        for (JsonNode node : response.path("items")) {
            JsonNode result = node.has("index") ? node.get("index") : node.path("delete");
            String id = result.path("_id").asText("-1");
            String type = result.path("error").path("type").asText("");
            String reason = result.path("error").path("reason").asText("");
            items.add(new Item(parseId(id), result.path("status").asInt(0), type, reason));
        }
        return new BulkResult(items, response.path("took").asLong(System.currentTimeMillis() - started));
    }

    /**
     * 409 核实：读别名（覆盖全部月度索引）里同一 _id + datasetKey 的文档。
     * 用 _search 而不是 GET /_doc/{id}，因为 GET 不能跨通配符索引，而 _id 只在某个月度索引里。
     */
    @Override
    public Optional<Existing> existing(long docId, String datasetKey) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        ObjectNode bool = body.putObject("query").putObject("bool");
        bool.putArray("filter")
                .addObject().putObject("ids").putArray("values").add(String.valueOf(docId));
        bool.withArray("filter").addObject().putObject("term").put("datasetKey", datasetKey);
        body.put("size", 1);
        body.putArray("_source").add("contentDigest").add("officialKey").add("datasetKey").add("docVersion");

        Request request = new Request("POST", "/" + readTarget() + "/_search");
        request.setJsonEntity(body.toString());
        JsonNode response;
        try {
            response = client.json(request);
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
        JsonNode hit = response.path("hits").path("hits").path(0);
        if (hit == null || hit.isMissingNode() || hit.isNull()) {
            return Optional.empty();
        }
        JsonNode source = hit.path("_source");
        return Optional.of(new Existing(hit.path("_version").asLong(0),
                source.path("contentDigest").asText(null),
                hit.path("_index").asText(""),
                source.path("datasetKey").asText(datasetKey)));
    }

    private String readTarget() {
        return client.readTarget();
    }

    private static long parseId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
