package com.xiaomi.eagle.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * {@link QuerySearchPort} 的低阶 REST 实现。
 *
 * <p>ES 未启用（{@code eagle.search.es.enabled=false}）时不抛启动异常，而是每次调用抛
 * {@link IOException}：查询入口据此返回 FAILED，而不是让整个应用起不来。
 */
@Slf4j
@Component
public class EsQuerySearchPort implements QuerySearchPort {

    private final ObjectProvider<RestClient> clientProvider;
    private final ObjectMapper mapper = new ObjectMapper();

    public EsQuerySearchPort(ObjectProvider<RestClient> clientProvider) {
        this.clientProvider = clientProvider;
    }

    @Override
    public JsonNode search(List<String> targets, JsonNode body) throws IOException {
        Request request = new Request("POST", "/" + target(targets) + "/_search");
        request.setJsonEntity(body.toString());
        request.addParameter("allow_no_indices", "false");
        request.addParameter("ignore_unavailable", "false");
        return json(request);
    }

    @Override
    public boolean indexExists(String index) throws IOException {
        Response response = require().performRequest(new Request("HEAD", "/" + index));
        return response.getStatusLine().getStatusCode() == 200;
    }

    @Override
    public String openPit(List<String> targets, String keepAlive) throws IOException {
        Request request = new Request("POST", "/" + target(targets) + "/_pit");
        request.addParameter("keep_alive", keepAlive == null || keepAlive.isBlank() ? "1m" : keepAlive);
        JsonNode node = json(request);
        String id = node.path("id").asText("");
        if (id.isBlank()) {
            throw new IOException("ES 未返回 PIT id：" + node);
        }
        return id;
    }

    @Override
    public void closePit(String pitId) throws IOException {
        if (pitId == null || pitId.isBlank()) {
            return;
        }
        Request request = new Request("DELETE", "/_pit");
        ObjectNode body = mapper.createObjectNode();
        body.put("id", pitId);
        request.setJsonEntity(body.toString());
        try {
            require().performRequest(request);
            log.debug("PIT 已释放 id={}", pitId);
        } catch (ResponseException e) {
            // PIT 过期后关闭会 404：幂等语义下不算失败，也不能覆盖调用方的真实异常
            int status = e.getResponse().getStatusLine().getStatusCode();
            if (status != 404) {
                throw e;
            }
            log.debug("PIT 已不存在，视为释放成功 id={}", pitId);
        }
    }

    @Override
    public JsonNode getDocument(String target, String id) throws IOException {
        Request request = new Request("GET", "/" + target + "/_doc/" + id);
        try {
            return json(request);
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                ObjectNode missing = mapper.createObjectNode();
                missing.put("found", false);
                return missing;
            }
            throw e;
        }
    }

    private String target(List<String> targets) {
        if (targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException("查询目标索引不能为空");
        }
        return String.join(",", targets);
    }

    private RestClient require() throws IOException {
        RestClient client = clientProvider.getIfAvailable();
        if (client == null) {
            throw new IOException("ES 未启用（eagle.search.es.enabled=false），查询内核暂不可用");
        }
        return client;
    }

    private JsonNode json(Request request) throws IOException {
        Response response = require().performRequest(request);
        String text = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        return text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text);
    }
}
