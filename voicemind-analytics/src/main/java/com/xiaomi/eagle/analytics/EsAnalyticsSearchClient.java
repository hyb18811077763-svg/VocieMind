package com.xiaomi.eagle.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHost;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 轻量级 Elasticsearch 7.17 REST 客户端：支持索引存在性检查、_search、_count、PIT 打开/关闭。
 */
@Slf4j
@Component
public class EsAnalyticsSearchClient {

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();

    public EsAnalyticsSearchClient(
            @Value("${voicemind.analytics.es.uris:http://127.0.0.1:9200}") String uris) {
        String[] parts = uris.split(",");
        List<HttpHost> hosts = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                hosts.add(HttpHost.create(trimmed));
            }
        }
        RestClientBuilder builder = RestClient.builder(hosts.toArray(HttpHost[]::new));
        this.restClient = builder.build();
    }

    public boolean indexExists(String indexName) {
        try {
            Request req = new Request("HEAD", "/" + indexName);
            Response resp = restClient.performRequest(req);
            int code = resp.getStatusLine().getStatusCode();
            return code >= 200 && code < 300;
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return false;
            }
            throw new IllegalStateException("ES HEAD 检查失败: " + indexName, e);
        } catch (IOException e) {
            throw new IllegalStateException("ES 连接失败: " + indexName, e);
        }
    }

    public JsonNode search(List<String> indices, JsonNode body) {
        String target = String.join(",", indices);
        return postJson("/" + target + "/_search", body);
    }

    public String openPit(List<String> indices, String keepAlive) {
        try {
            String target = String.join(",", indices);
            Request req = new Request("POST", "/" + target + "/_pit?keep_alive=" + keepAlive);
            Response resp = restClient.performRequest(req);
            JsonNode node = mapper.readTree(EntityUtils.toString(resp.getEntity(), StandardCharsets.UTF_8));
            String id = node.path("id").asText("");
            return id.isBlank() ? null : id;
        } catch (Exception e) {
            log.debug("打开 ES PIT 失败，回退常规索引查询: {}", e.getMessage());
            return null;
        }
    }

    public void closePit(String pitId) {
        if (pitId == null || pitId.isBlank()) {
            return;
        }
        try {
            ObjectNode body = mapper.createObjectNode().put("id", pitId);
            postJson("/_pit", body, "DELETE");
        } catch (Exception e) {
            log.debug("关闭 ES PIT 忽略异常: {}", e.getMessage());
        }
    }

    public JsonNode searchWithPit(String pitId, String keepAlive, ObjectNode body) {
        ObjectNode copy = body.deepCopy();
        ObjectNode pit = copy.putObject("pit");
        pit.put("id", pitId);
        pit.put("keep_alive", keepAlive);
        return postJson("/_search", copy);
    }

    private JsonNode postJson(String endpoint, JsonNode body) {
        return postJson(endpoint, body, "POST");
    }

    private JsonNode postJson(String endpoint, JsonNode body, String method) {
        try {
            Request req = new Request(method, endpoint);
            req.setJsonEntity(mapper.writeValueAsString(body));
            Response resp = restClient.performRequest(req);
            String raw = EntityUtils.toString(resp.getEntity(), StandardCharsets.UTF_8);
            return mapper.readTree(raw);
        } catch (IOException e) {
            throw new IllegalStateException("ES 请求失败 [" + method + " " + endpoint + "]: " + e.getMessage(), e);
        }
    }

    @PreDestroy
    public void shutdown() {
        try {
            restClient.close();
        } catch (IOException ignored) {
        }
    }
}
