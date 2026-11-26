package com.xiaomi.eagle.official.reconcile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.official.es.OfficialEsClient;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * ES 只读快照实现：在官方读别名上查询（别名覆盖全部月度索引，跨月重复才能被发现）。
 *
 * <p>查询异常一律上抛，由对账层判 UNKNOWN —— 绝不把"查不到"降级成"零条"
 * （那会让对账把整月判成 MISSING，进而触发无意义的全量重投）。
 */
@Slf4j
@Component
public class EsOfficialIndexSnapshot implements OfficialIndexSnapshot {

    private static final String[] SOURCE_FIELDS = {"contentDigest", "officialKey", "datasetKey", "docVersion",
            "bizDate"};

    private final OfficialEsClient client;
    private final ObjectMapper mapper;

    public EsOfficialIndexSnapshot(OfficialEsClient client) {
        this.client = client;
        this.mapper = client.mapper();
    }

    @Override
    public Optional<VersionedDoc> find(String datasetKey, long docId) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        ObjectNode bool = body.putObject("query").putObject("bool");
        bool.putArray("filter").addObject().putObject("ids").putArray("values").add(String.valueOf(docId));
        bool.withArray("filter").addObject().putObject("term").put("datasetKey", datasetKey);
        body.put("size", 1);
        addSource(body);
        JsonNode response = search(body);
        JsonNode hit = response.path("hits").path("hits").path(0);
        if (hit == null || hit.isMissingNode() || hit.isNull()) {
            return Optional.empty();
        }
        return Optional.of(toDoc(hit, datasetKey));
    }

    @Override
    public List<VersionedDoc> scan(String datasetKey, int limit) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        ObjectNode bool = body.putObject("query").putObject("bool");
        bool.putArray("filter").addObject().putObject("term").put("datasetKey", datasetKey);
        bool.withArray("filter").addObject().putObject("exists").put("field", "officialKey");
        body.put("size", Math.max(1, limit));
        addSource(body);
        JsonNode response = search(body);
        List<VersionedDoc> out = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            out.add(toDoc(hit, datasetKey));
        }
        return out;
    }

    private JsonNode search(ObjectNode body) throws IOException {
        Request request = new Request("POST", "/" + client.readTarget() + "/_search");
        request.setJsonEntity(body.toString());
        try {
            return client.json(request);
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return mapper.createObjectNode();   // 别名还不存在 = 还没有任何官方文档
            }
            throw e;
        }
    }

    private VersionedDoc toDoc(JsonNode hit, String datasetKey) {
        JsonNode source = hit.path("_source");
        String id = hit.path("_id").asText("0");
        long docId;
        try {
            docId = Long.parseLong(id);
        } catch (NumberFormatException e) {
            docId = 0L;
        }
        return new VersionedDoc(docId,
                hit.path("_index").asText(""),
                hit.path("_version").asLong(source.path("docVersion").asLong(0)),
                source.path("contentDigest").asText(null),
                source.path("officialKey").asText(null),
                source.path("datasetKey").asText(datasetKey),
                source.path("bizDate").asText(null));
    }

    private void addSource(ObjectNode body) {
        var array = body.putArray("_source");
        for (String field : SOURCE_FIELDS) {
            array.add(field);
        }
    }
}
