package com.xiaomi.eagle.official.readiness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.official.es.OfficialEsClient;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用 ES 实际 {@code _search + size:0} 取可见条数（不是读我们的计数器）。
 *
 * <p>为什么必须打真实 ES：就绪检查要回答的是"用户能不能搜到"，而不是
 * "我们自己记了多少条已投影"。只有 ES 的 total 才是外部事实；mongo 计数与它不一致，
 * 正是需要拦住发布的场景（刷新没生效、写到了另一个索引、别名没挂上）。
 *
 * <p>404（读别名还不存在）按 0 处理：别名不存在确实意味着"任何人都搜不到"，
 * 这是一个可解释的事实，且后续与 PROJECTED 比较自然会报 SEARCH_NOT_VISIBLE。
 */
@Slf4j
@Component
public class EsOfficialReadinessSearchPort implements OfficialReadinessSearchPort {

    private final OfficialEsClient client;
    private final ObjectMapper mapper;

    public EsOfficialReadinessSearchPort(OfficialEsClient client) {
        this.client = client;
        this.mapper = client.mapper();
    }

    @Override
    public long visibleCount(String datasetKey) throws IOException {
        return visibleCount(datasetKey, null, null, null);
    }

    /**
     * 范围可见数：{@code datasetKey} 必选，{@code sku} / {@code publishTime} 窗口可选。
     *
     * <p>{@code publishTime} 在索引里是 date 类型，所以窗口直接用 ISO 时间串（业务时区 00:00），
     * 不用毫秒值——时区换算交给 ES 的 date 解析，避免两套换算口径。
     */
    @Override
    public long visibleCount(String datasetKey, String sku, Long fromEpochMs, Long toEpochMs)
            throws IOException {
        List<Object> filters = new ArrayList<>();
        filters.add(Map.of("term", Map.of("datasetKey", datasetKey)));
        if (sku != null && !sku.isBlank()) {
            filters.add(Map.of("term", Map.of("sku", sku.trim())));
        }
        if (fromEpochMs != null || toEpochMs != null) {
            Map<String, Object> bounds = new LinkedHashMap<>();
            if (fromEpochMs != null) {
                bounds.put("gte", timeText(fromEpochMs));
            }
            if (toEpochMs != null) {
                bounds.put("lt", timeText(toEpochMs));
            }
            filters.add(Map.of("range", Map.of("publishTime", bounds)));
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("size", 0);
        body.put("track_total_hits", true);
        body.putObject("query").putObject("bool").putPOJO("filter", filters);
        Request request = new Request("POST", "/" + client.readTarget() + "/_search");
        request.setJsonEntity(body.toString());

        JsonNode response;
        try {
            response = client.json(request);
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                log.info("official 就绪检查：读别名尚不存在，按 0 条可见处理 alias={}", client.readTarget());
                return 0L;
            }
            throw e;
        }
        JsonNode hits = response.path("hits");
        JsonNode total = hits.path("total");
        if (total.hasNonNull("value")) {
            return total.get("value").asLong();
        }
        if (total.isNumber()) {
            return total.asLong();
        }
        // 结构不认识（代理返回了错误页 / ES 版本差异）：宁可判 UNKNOWN，也不返回 0
        throw new IOException("ES _search 未返回 hits.total，无法确认可见数量: " + hits);
    }

    /** 毫秒 → 业务时区的 ISO 本地时间串（左闭右开区间的端点）。 */
    private static String timeText(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), OfficialTimes.ZONE).toString();
    }
}
