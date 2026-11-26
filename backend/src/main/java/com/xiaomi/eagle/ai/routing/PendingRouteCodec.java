package com.xiaomi.eagle.ai.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.routing.RouteModels.Decision;
import com.xiaomi.eagle.ai.routing.RouteModels.MissingField;
import com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute;
import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteSource;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteTask;
import com.xiaomi.eagle.ai.routing.RouteModels.Scope;
import com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 待澄清计划的编解码：只读写业务字段和版本号。
 *
 * <p>持久化位置是既有 answer_json（不新建会话表），所以必须能容忍旧消息没有该字段、
 * 以及被手改坏的节点：任何非法内容一律当作"没有待澄清"，绝不拿坏数据去拼范围。
 */
public final class PendingRouteCodec {

    private PendingRouteCodec() {
    }

    /** 反序列化；不合法返回 null（调用方据此按新问题处理）。 */
    public static PendingRoute fromNode(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String createdAt = text(node, "createdAt");
        String routerVersion = text(node, "routerVersion");
        String datasetVersion = text(node, "datasetVersion");
        String requestId = text(node, "requestId");
        if (createdAt == null || routerVersion == null || requestId == null) {
            return null;
        }
        List<RouteTask> tasks = new ArrayList<>();
        JsonNode taskNodes = node.get("tasks");
        if (taskNodes != null && taskNodes.isArray()) {
            int index = 1;
            for (JsonNode taskNode : taskNodes) {
                TaskType type = parseTask(taskNode.asText(null));
                if (type != null) {
                    tasks.add(new RouteTask("t" + index++, type));
                }
            }
        }
        JsonNode scopeNode = node.get("scope");
        Scope scope = Scope.unresolved();
        if (scopeNode != null && scopeNode.isObject()) {
            ScopeKind kind = parseScopeKind(text(scopeNode, "scopeKind"));
            scope = new Scope(kind == null ? ScopeKind.UNRESOLVED : kind, null,
                    text(scopeNode, "sku"), null, text(scopeNode, "category"),
                    date(scopeNode, "startDate"), date(scopeNode, "endDate"), "INHERITED");
        }
        List<MissingField> missing = new ArrayList<>();
        JsonNode missingNodes = node.get("missingFields");
        if (missingNodes != null && missingNodes.isArray()) {
            for (JsonNode field : missingNodes) {
                try {
                    missing.add(MissingField.valueOf(field.asText("")));
                } catch (IllegalArgumentException ignored) {
                    // 未知待补字段忽略：宁可重新追问，也不拿未知字段拼计划。
                }
            }
        }
        RoutePlan plan = new RoutePlan(routerVersion, Decision.NEEDS_CLARIFICATION, tasks, scope,
                missing, text(node, "reasonCode"), null, RouteSource.RULE, tasks.size());
        return new PendingRoute(requestId, routerVersion, datasetVersion, createdAt, plan);
    }

    /** TTL 与版本一致性：过期或版本变化都不能直接复用旧范围。 */
    public static boolean stillValid(PendingRoute pending, String currentRouterVersion,
                                     String currentDatasetVersion, Duration ttl) {
        if (pending == null || pending.plan() == null) {
            return false;
        }
        try {
            Instant created = Instant.parse(pending.createdAt());
            if (Duration.between(created, Instant.now()).compareTo(ttl) > 0) {
                return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
        if (currentRouterVersion != null && !currentRouterVersion.equals(pending.routerVersion())) {
            return false;
        }
        return currentDatasetVersion == null || currentDatasetVersion.equals(pending.datasetVersion());
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText(null);
    }

    private static LocalDate date(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static TaskType parseTask(String name) {
        if (name == null) {
            return null;
        }
        try {
            return TaskType.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ScopeKind parseScopeKind(String name) {
        if (name == null) {
            return null;
        }
        try {
            return ScopeKind.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
