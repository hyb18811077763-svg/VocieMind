package com.xiaomi.eagle.official.es;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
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

/**
 * 官方通道的最小 ES 客户端（低阶 REST，与项目既有风格一致）。
 *
 * <p>为什么不注入 {@code ReviewIndexGateway}：它是旧链路的写入口，写死了物理索引与
 * {@code external_gte}；官方通道要的是"月度索引 + external 严格版本 + 新字段"，
 * 复用会强迫改旧类。这里只共享同一个 {@link RestClient} Bean（连接池不翻倍）。
 *
 * <p>ES 未启用（{@code eagle.search.es.enabled=false}）时不抛启动异常，而是<b>每次调用</b>
 * 抛 IOException：投影侧据此判"可重试"，义务留在 Mongo，等 ES 打开后自动补。
 */
@Slf4j
@Component
public class OfficialEsClient {

    private final ObjectProvider<RestClient> clientProvider;
    private final OfficialEsIndexContract contract;
    private final OfficialProjectionProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();

    public OfficialEsClient(ObjectProvider<RestClient> clientProvider, OfficialEsIndexContract contract,
                            OfficialProjectionProperties properties) {
        this.clientProvider = clientProvider;
        this.contract = contract;
        this.properties = properties;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    /** 读目标：读别名（覆盖全部月度索引）。 */
    public String readTarget() {
        return contract.readTarget();
    }

    public boolean available() {
        return clientProvider.getIfAvailable() != null;
    }

    public RestClient require() throws IOException {
        RestClient client = clientProvider.getIfAvailable();
        if (client == null) {
            throw new IOException("ES 未启用（eagle.search.es.enabled=false），官方投影暂不可用");
        }
        return client;
    }

    public JsonNode json(Request request) throws IOException {
        Response response = require().performRequest(request);
        String text = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        return text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text);
    }

    public boolean exists(String index) throws IOException {
        Response response = require().performRequest(new Request("HEAD", "/" + index));
        return response.getStatusLine().getStatusCode() == 200;
    }

    /** 建月度索引（不存在才建）+ 挂到读别名上；幂等，可被并发调用。 */
    public void ensureIndex(String index) throws IOException {
        if (exists(index)) {
            return;
        }
        Request create = new Request("PUT", "/" + index);
        create.setJsonEntity(contract.mapping().toString());
        try {
            require().performRequest(create);
            log.info("official ES 月度索引已创建 index={} alias={}", index, contract.readTarget());
        } catch (ResponseException e) {
            if (!String.valueOf(e.getMessage()).contains("resource_already_exists_exception")) {
                throw e;
            }
        }
        ObjectNode payload = mapper.createObjectNode();
        payload.putArray("actions").addObject().putObject("add")
                .put("index", index).put("alias", contract.readTarget());
        Request alias = new Request("POST", "/_aliases");
        alias.setJsonEntity(payload.toString());
        try {
            require().performRequest(alias);
        } catch (ResponseException e) {
            // 别名已存在同一 index 会 400：幂等语义下可以忽略
            log.debug("official 别名挂载幂等忽略 index={}: {}", index, e.getMessage());
        }
    }

    public String refreshTarget() {
        return properties.isRefreshAfterWrite() ? contract.readTarget() : null;
    }
}
