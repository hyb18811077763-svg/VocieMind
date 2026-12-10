package com.xiaomi.eagle.ai.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.util.List;

/**
 * 路由候选的持久化编码。
 *
 * <p>不用 Jackson 直接序列化 record：本地默认 ObjectMapper 没注册 JavaTimeModule 时
 * LocalDate 会直接抛错。手写稳定的字符串字段，跨版本/跨进程都能读回来。
 */
public final class RouteHints {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RouteHints() {
    }

    public static String encode(AiV2Models.RouteIntent intent) {
        return encode(intent, null);
    }

    public static String encode(AiV2Models.RouteIntent intent, String callerUser) {
        if (intent == null) {
            return null;
        }
        ObjectNode node = MAPPER.createObjectNode();
        node.put("question", intent.question());
        node.put("task", intent.task());
        node.put("sku", intent.sku());
        node.put("category", intent.category());
        node.put("datasetKey", intent.datasetKey());
        node.put("startDate", intent.startDate() == null ? null : intent.startDate().toString());
        node.put("endDate", intent.endDate() == null ? null : intent.endDate().toString());
        node.put("conditional", intent.conditional());
        // 是否「页面锁定范围」决定问句日期能不能覆盖它，必须一起存：重启后重放不能改变这条语义。
        node.put("rangeLocked", intent.rangeLocked());
        if (callerUser != null && !callerUser.isBlank()) {
            node.put("callerUser", callerUser.trim());
        }
        // 平台筛选必须一起持久化：漏存会让重放/重启后的请求悄悄退回「不限平台」，
        // 数字与用户提交时的筛选就不一致了。
        var platforms = node.putArray("platforms");
        if (intent.platforms() != null) {
            intent.platforms().forEach(platforms::add);
        }
        return node.toString();
    }

    public static String extractCallerUser(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return text(MAPPER.readTree(json), "callerUser");
        } catch (Exception e) {
            return null;
        }
    }

    public static AiV2Models.RouteIntent decode(String json, AiRequestRecord fallback) {
        if (json == null || json.isBlank()) {
            return fromRecord(fallback);
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            List<String> platforms = new java.util.ArrayList<>();
            node.path("platforms").forEach(item -> {
                if (item != null && !item.asText().isBlank()) {
                    platforms.add(item.asText());
                }
            });
            return new AiV2Models.RouteIntent(text(node, "question"),
                    text(node, "task") == null ? "OVERVIEW" : text(node, "task"),
                    text(node, "sku"), text(node, "category"), text(node, "datasetKey"),
                    date(node, "startDate"), date(node, "endDate"),
                    node.path("conditional").asBoolean(false), platforms,
                    node.path("rangeLocked").asBoolean(false));
        } catch (Exception e) {
            return fromRecord(fallback);
        }
    }

    public static AiV2Models.RouteIntent fromRecord(AiRequestRecord record) {
        if (record == null) {
            return new AiV2Models.RouteIntent("", "OVERVIEW", null, null, null, null, null, false);
        }
        LocalDate businessDate = null;
        try {
            businessDate = record.getBusinessDate() == null ? null : LocalDate.parse(record.getBusinessDate());
        } catch (RuntimeException ignored) {
            // 脏日期不阻断执行：范围交给 G2 用默认窗口
        }
        return new AiV2Models.RouteIntent(record.getQuestion(), "OVERVIEW", record.getSku(), null,
                record.getDatasetKey(), businessDate == null ? null : businessDate.minusDays(6),
                businessDate, false, List.of(), false);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    private static LocalDate date(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
