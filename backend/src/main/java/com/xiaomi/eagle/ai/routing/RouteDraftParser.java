package com.xiaomi.eagle.ai.routing;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.xiaomi.eagle.ai.routing.RouteModels.Decision;
import static com.xiaomi.eagle.ai.routing.RouteModels.MissingField;
import static com.xiaomi.eagle.ai.routing.RouteModels.RouteDraft;
import static com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import static com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import static com.xiaomi.eagle.ai.routing.RouteModels.TimeKind;
import static com.xiaomi.eagle.ai.routing.RouteModels.TimeSpec;

/**
 * 路由草稿的严格解析器：只接受「一个完整 JSON 对象 + 已知字段 + 合法枚举」。
 *
 * <p>刻意不做宽容修复：代码围栏、前后解释文字、缺字段、未知字段、重复键、错误类型
 * 一律判失败，交由 Java 走规则兜底或澄清。原因是一旦「猜着修成 READY」，
 * 就等于让模型解析失败也能驱动一次业务查询，范围无人校验。
 *
 * <p>大小上限 16KiB：正常草稿不到 1KiB，超限只可能是注入或跑飞。
 */
@Component
public class RouteDraftParser {

    /** 模型回复上限，超过直接判失败。 */
    public static final int MAX_DRAFT_BYTES = 16 * 1024;

    private static final Set<String> DRAFT_FIELDS = Set.of(
            "schemaVersion", "decision", "tasks", "scopeKind", "skuRef", "categoryRef",
            "time", "missingFields", "clarificationQuestion");
    private static final Set<String> TIME_FIELDS = Set.of("kind", "startDate", "endDate");
    private static final int SCHEMA_VERSION = 1;
    /** 单句最多三个任务：更多说明模型在猜，不做静默截断。 */
    public static final int MAX_TASKS = 3;

    private final ObjectMapper strict;

    public RouteDraftParser() {
        this.strict = new ObjectMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /** 解析失败时抛出受控异常，reasonCode 直接进入 route.reasonCode 与日志。 */
    public static class RouteParseException extends RuntimeException {
        private final String reasonCode;

        public RouteParseException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        public String reasonCode() {
            return reasonCode;
        }
    }

    public RouteDraft parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new RouteParseException("ROUTE_INVALID", "模型未返回内容");
        }
        byte[] bytes = raw.trim().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DRAFT_BYTES) {
            throw new RouteParseException("ROUTE_TOO_LARGE", "路由草稿超过 16KiB");
        }
        String text = raw.trim();
        if (!text.startsWith("{") || !text.endsWith("}")) {
            // 代码围栏或前后解释文字一律拒绝，不做"提取其中 JSON"的宽容处理。
            throw new RouteParseException("ROUTE_INVALID", "路由草稿必须是单个 JSON 对象");
        }
        JsonNode root;
        try {
            root = strict.readTree(text);
        } catch (Exception e) {
            String reason = e.getMessage() != null && e.getMessage().contains("Duplicate field")
                    ? "ROUTE_DUPLICATE_KEY" : "ROUTE_INVALID";
            throw new RouteParseException(reason, "路由草稿 JSON 不合法");
        }
        if (root == null || !root.isObject()) {
            throw new RouteParseException("ROUTE_INVALID", "路由草稿不是 JSON 对象");
        }
        requireKnownFields(root, DRAFT_FIELDS);
        int schemaVersion = intValue(root, "schemaVersion", 0);
        if (schemaVersion != SCHEMA_VERSION) {
            throw new RouteParseException("ROUTE_SCHEMA_UNSUPPORTED", "schemaVersion 只支持 1");
        }
        Decision decision = enumValue(Decision.class, textValue(root, "decision"), "decision");
        List<TaskType> tasks = taskList(root.get("tasks"));
        ScopeKind scopeKind = enumValue(ScopeKind.class, textValue(root, "scopeKind"), "scopeKind");
        TimeSpec time = time(root.get("time"));
        List<MissingField> missing = missingList(root.get("missingFields"));
        String skuRef = optionalText(root, "skuRef");
        String categoryRef = optionalText(root, "categoryRef");
        String question = optionalText(root, "clarificationQuestion");
        if (decision == Decision.READY && tasks.isEmpty()) {
            throw new RouteParseException("ROUTE_INVALID", "READY 必须给出至少一个任务");
        }
        return new RouteDraft(decision, tasks, scopeKind, skuRef, categoryRef, time, missing, question);
    }

    private void requireKnownFields(JsonNode node, Set<String> allowed) {
        node.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) {
                throw new RouteParseException("ROUTE_UNKNOWN_FIELD", "未知字段 " + name);
            }
        });
    }

    private List<TaskType> taskList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new RouteParseException("ROUTE_INVALID", "tasks 必须是数组");
        }
        Set<TaskType> unique = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new RouteParseException("ROUTE_INVALID", "tasks 元素必须是字符串");
            }
            unique.add(enumValue(TaskType.class, item.asText(), "tasks"));
        }
        if (unique.size() > MAX_TASKS) {
            throw new RouteParseException("ROUTE_TOO_MANY_TASKS", "任务超过 3 个");
        }
        return List.copyOf(unique);
    }

    private TimeSpec time(JsonNode node) {
        if (node == null || node.isNull()) {
            return new TimeSpec(TimeKind.DEFAULT, null, null);
        }
        if (!node.isObject()) {
            throw new RouteParseException("ROUTE_INVALID", "time 必须是对象");
        }
        requireKnownFields(node, TIME_FIELDS);
        TimeKind kind = enumValue(TimeKind.class, textValue(node, "kind"), "time.kind");
        String start = optionalText(node, "startDate");
        String end = optionalText(node, "endDate");
        // 契约：EXPLICIT 必须两端都有；非 EXPLICIT 不得携带日期，避免模型用 kind=DEFAULT 偷塞日期。
        if (kind == TimeKind.EXPLICIT) {
            if (start == null || end == null) {
                throw new RouteParseException("ROUTE_INVALID", "EXPLICIT 必须给 startDate 与 endDate");
            }
        } else if (start != null || end != null) {
            throw new RouteParseException("ROUTE_INVALID", "非 EXPLICIT 不得携带 startDate/endDate");
        }
        return new TimeSpec(kind, start, end);
    }

    private List<MissingField> missingList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new RouteParseException("ROUTE_INVALID", "missingFields 必须是数组");
        }
        List<MissingField> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new RouteParseException("ROUTE_INVALID", "missingFields 元素必须是字符串");
            }
            MissingField field = enumValue(MissingField.class, item.asText(), "missingFields");
            if (!out.contains(field)) {
                out.add(field);
            }
        }
        return List.copyOf(out);
    }

    private String textValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            throw new RouteParseException("ROUTE_MISSING_FIELD", "缺少字段 " + field);
        }
        if (!value.isTextual()) {
            throw new RouteParseException("ROUTE_INVALID", field + " 必须是字符串");
        }
        return value.asText();
    }

    private String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new RouteParseException("ROUTE_INVALID", field + " 必须是字符串");
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private int intValue(JsonNode node, String field, int fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isInt()) {
            throw new RouteParseException("ROUTE_INVALID", field + " 必须是整数");
        }
        return value.asInt();
    }

    private <E extends Enum<E>> E enumValue(Class<E> type, String raw, String field) {
        if (raw == null) {
            throw new RouteParseException("ROUTE_MISSING_FIELD", "缺少字段 " + field);
        }
        try {
            return Enum.valueOf(type, raw.trim());
        } catch (IllegalArgumentException e) {
            throw new RouteParseException("ROUTE_INVALID", field + " 取值非法：" + raw);
        }
    }
}
