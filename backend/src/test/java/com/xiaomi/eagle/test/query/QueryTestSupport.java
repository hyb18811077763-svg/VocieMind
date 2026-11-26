package com.xiaomi.eagle.test.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.query.ProductCatalogPort;
import com.xiaomi.eagle.query.QuerySearchPort;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 测试替身：只实现「发请求 / 返回脚本响应」，不连真实 ES。
 *
 * <p>记录每次请求的 targets 与 body，测试才能断言「跨月拼了两个索引」「左闭右开」
 * 这类只有看请求体才能验的契约；PIT 开关也记下来，用来验 finally 释放。
 */
public final class QueryTestSupport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private QueryTestSupport() {
    }

    public static JsonNode json(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException("测试 JSON 非法：" + raw, e);
        }
    }

    public static ObjectNode obj() {
        return MAPPER.createObjectNode();
    }

    /** 健康响应：无超时、无分片失败、0 命中。 */
    public static ObjectNode emptyResponse() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("timed_out", false);
        node.putObject("_shards").put("failed", 0);
        ObjectNode hits = node.putObject("hits");
        hits.putObject("total").put("value", 0);
        hits.putArray("hits");
        node.putObject("aggregations");
        return node;
    }

    /** 假查询端口。 */
    public static final class FakeSearchPort implements QuerySearchPort {

        private final Set<String> existing = new LinkedHashSet<>();
        private final List<List<String>> searchTargets = new ArrayList<>();
        private final List<JsonNode> searchBodies = new ArrayList<>();
        private final List<String> openedPits = new ArrayList<>();
        private final List<String> closedPits = new ArrayList<>();
        private Function<JsonNode, JsonNode> responder = body -> emptyResponse();
        private boolean failSearch;
        private boolean failAfterOpenPit;

        public FakeSearchPort withIndex(String index) {
            existing.add(index);
            return this;
        }

        public FakeSearchPort withoutIndex(String index) {
            existing.remove(index);
            return this;
        }

        public FakeSearchPort respond(Function<JsonNode, JsonNode> responder) {
            this.responder = responder;
            return this;
        }

        public FakeSearchPort respondWith(JsonNode response) {
            this.responder = body -> response;
            return this;
        }

        public FakeSearchPort failing() {
            this.failSearch = true;
            return this;
        }

        /** PIT 已开启后再失败：验证异常路径也会释放。 */
        public FakeSearchPort failingAfterPit() {
            this.failAfterOpenPit = true;
            return this;
        }

        public List<List<String>> searchTargets() {
            return searchTargets;
        }

        public List<JsonNode> searchBodies() {
            return searchBodies;
        }

        public JsonNode lastBody() {
            return searchBodies.get(searchBodies.size() - 1);
        }

        public List<String> openedPits() {
            return openedPits;
        }

        public List<String> closedPits() {
            return closedPits;
        }

        public int searchCalls() {
            return searchBodies.size();
        }

        @Override
        public JsonNode search(List<String> targets, JsonNode body) throws IOException {
            if (failSearch) {
                throw new IOException("模拟 ES 不可用");
            }
            if (failAfterOpenPit && !openedPits.isEmpty() && searchBodies.size() >= 1) {
                throw new IOException("模拟深分页中途失败");
            }
            searchTargets.add(List.copyOf(targets));
            searchBodies.add(body.deepCopy());
            return responder.apply(body);
        }

        @Override
        public boolean indexExists(String index) {
            return existing.contains(index);
        }

        @Override
        public String openPit(List<String> targets, String keepAlive) {
            openedPits.add("pit-" + openedPits.size());
            return openedPits.get(openedPits.size() - 1);
        }

        @Override
        public void closePit(String pitId) {
            closedPits.add(pitId);
        }

        @Override
        public JsonNode getDocument(String target, String id) {
            return obj();
        }
    }

    /** 假商品维表：7001 在售、7003 已下架（历史仍可查）、9601 在售。 */
    public static final class FakeCatalog implements ProductCatalogPort {

        private final List<Row> products = new ArrayList<>(List.of(
                new Row(1L, "7001", "星耀精华 30ml", "在售", "EXT-7001", 10L, 100L),
                new Row(2L, "7003", "星耀面霜 50g", "已下架", "EXT-7003", 10L, 100L),
                new Row(3L, "9601", "纯净水乳", "在售", "EXT-9601", 11L, 101L)));
        private final List<AliasRow> aliases = new ArrayList<>(List.of(
                new AliasRow("ALIAS", "双星套装", 1L),
                new AliasRow("ALIAS", "双星套装", 2L),
                new AliasRow("ALIAS", "小星瓶", 1L),
                new AliasRow("SERIES", "星耀系列", 1L),
                new AliasRow("SERIES", "星耀系列", 2L)));

        @Override
        public List<Row> products() {
            return products;
        }

        @Override
        public List<AliasRow> aliases() {
            return aliases;
        }
    }

    /** 空商品维表：验证「全部商品」在没有可查询商品时显式拒绝，而不是退化成无过滤查询。 */
    public static final class EmptyCatalog implements ProductCatalogPort {

        @Override
        public List<Row> products() {
            return List.of();
        }

        @Override
        public List<AliasRow> aliases() {
            return List.of();
        }
    }

    /** 空响应里的 hits 数组追加明细（证据测试用）。 */
    public static ObjectNode withHits(ObjectNode response, JsonNode... docs) {
        ObjectNode hits = (ObjectNode) response.get("hits");
        ArrayNode array = (ArrayNode) hits.get("hits");
        for (JsonNode doc : docs) {
            array.add(doc);
        }
        ((ObjectNode) hits.get("total")).put("value", docs.length);
        return response;
    }

    public static Set<String> setOf(String... values) {
        return new HashSet<>(List.of(values));
    }
}
