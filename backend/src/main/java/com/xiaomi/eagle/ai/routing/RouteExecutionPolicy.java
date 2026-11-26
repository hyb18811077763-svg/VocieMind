package com.xiaomi.eagle.ai.routing;

import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.Scope;
import com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import com.xiaomi.eagle.common.BusinessException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 执行前范围闸门：分析 Agent 想调的每个工具都要先经过这里。
 *
 * <p>为什么不能只在最终文案上校验：模型完全可以"答得对但查错了"——比如问精华A却查了全盘，
 * 数字看起来合理却换了主体。这里在真正取数之前就把范围钉死：
 * 没传范围就注入计划范围，传了不同范围直接拒绝，商品问题不得悄悄退成全盘。
 */
@Component
public class RouteExecutionPolicy {

    /**
     * 校验并返回可执行参数（新 Map，不改调用方原件）。
     * 拒绝时抛 {@link BusinessException}，桥接层会把它当作一次失败的工具有效计数。
     */
    public Map<String, Object> validateAndNormalize(String tool, Map<String, Object> args, RoutePlan plan) {
        if (plan == null || plan.decision() != RouteModels.Decision.READY) {
            throw new BusinessException("ROUTE_NOT_READY：本次没有可执行的需求单，不能调用工具");
        }
        TaskType type = TaskType.ofTool(tool);
        if (type == null) {
            throw new BusinessException("TOOL_NOT_REGISTERED：" + tool);
        }
        if (!plan.has(type)) {
            throw new BusinessException("TOOL_NOT_IN_PLAN：「" + type.label()
                    + "」不在本次任务单里，不能调用 " + tool);
        }
        Map<String, Object> normalized = new LinkedHashMap<>(args == null ? Map.of() : args);
        Scope scope = plan.scope();
        String requestedSku = text(normalized.get("sku"));
        String requestedCategory = text(normalized.get("category"));

        switch (scope.scopeKind()) {
            case SKU -> {
                if (requestedSku != null && !sameName(requestedSku, scope.canonicalSku())) {
                    throw new BusinessException("ROUTE_SCOPE_VIOLATION：本次范围是「"
                            + scope.canonicalSku() + "」，不能查询「" + requestedSku + "」");
                }
                normalized.put("sku", scope.canonicalSku());
                // 单品范围不允许带品类：两者同时存在会被底层过滤成 0 条或悄悄换主体。
                normalized.remove("category");
            }
            case CATEGORY -> {
                if (requestedSku != null) {
                    throw new BusinessException("ROUTE_SCOPE_VIOLATION：本次范围是品类「"
                            + scope.canonicalCategory() + "」，不能改成商品查询");
                }
                if (requestedCategory != null && !sameName(requestedCategory, scope.canonicalCategory())) {
                    throw new BusinessException("ROUTE_SCOPE_VIOLATION：本次范围是品类「"
                            + scope.canonicalCategory() + "」，不能查询「" + requestedCategory + "」");
                }
                normalized.put("category", scope.canonicalCategory());
                normalized.remove("sku");
            }
            case ALL -> {
                if (requestedSku != null || requestedCategory != null) {
                    throw new BusinessException("ROUTE_SCOPE_VIOLATION：本次范围是全盘，不能缩小成商品或品类查询");
                }
                normalized.remove("sku");
                normalized.remove("category");
            }
            default -> throw new BusinessException("ROUTE_SCOPE_UNRESOLVED：范围未确认，不能取数");
        }
        // 排行只能在全盘/品类范围执行；单品排行没有业务含义。
        if (type == TaskType.RANKING && scope.scopeKind() == ScopeKind.SKU) {
            throw new BusinessException("ROUTE_SCOPE_VIOLATION：商品排行不能用于单个商品范围");
        }

        // 日期：允许缺省（注入计划窗口），不允许与计划不同的窗口，避免悄悄截断或扩窗。
        String requestedStart = text(normalized.get("startDate"));
        String requestedEnd = text(normalized.get("endDate"));
        String planStart = scope.startDate() == null ? null : scope.startDate().toString();
        String planEnd = scope.endDate() == null ? null : scope.endDate().toString();
        if (requestedStart != null && planStart != null && !requestedStart.equals(planStart)) {
            throw new BusinessException("ROUTE_DATE_VIOLATION：本次时间窗从 " + planStart
                    + " 开始，不能改成 " + requestedStart);
        }
        if (requestedEnd != null && planEnd != null && !requestedEnd.equals(planEnd)) {
            throw new BusinessException("ROUTE_DATE_VIOLATION：本次时间窗到 " + planEnd
                    + " 结束，不能改成 " + requestedEnd);
        }
        if (planStart != null) {
            normalized.put("startDate", planStart);
        }
        if (planEnd != null) {
            normalized.put("endDate", planEnd);
            // 只接受 date 的工具（动作手册）用窗口末日，保证与分析窗口一致。
            if (!normalized.containsKey("date") || text(normalized.get("date")) == null) {
                normalized.put("date", planEnd);
            }
        }
        String requestedDate = text(normalized.get("date"));
        if (requestedDate != null && planStart != null && planEnd != null
                && (requestedDate.compareTo(planStart) < 0 || requestedDate.compareTo(planEnd) > 0)) {
            throw new BusinessException("ROUTE_DATE_VIOLATION：日期 " + requestedDate + " 不在本次时间窗 "
                    + planStart + " ~ " + planEnd + " 内");
        }
        return normalized;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text) ? null : text;
    }

    /** 名称比较：去掉空格与"演示/护肤"前缀，允许"精华A"命中"演示护肤精华A"。 */
    private static boolean sameName(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        String a = left.replace(" ", "");
        String b = right.replace(" ", "");
        return a.equals(b) || a.replace("演示", "").replace("护肤", "")
                .equals(b.replace("演示", "").replace("护肤", ""));
    }
}
