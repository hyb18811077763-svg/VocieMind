package com.xiaomi.eagle.ai.agentscope;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiToolService;
import com.xiaomi.eagle.ai.routing.RouteExecutionPolicy;
import com.xiaomi.eagle.ai.routing.RouteModels;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 7 个只读工具在 AgentScope 里的唯一入口。
 *
 * <p>每次请求 new 一个 bridge：它持有本次 {@link AiRunContext}，串行执行工具、
 * 记录证据、发过程事件。模型一次返回 4 个工具调用时，第 4 个直接拒绝，
 * 不会绕过 3 次业务工具预算。
 *
 * <p>路由链路下再带一个 {@link RouteExecutionPolicy} 与本次计划：每个工具在真正取数前
 * 先过范围闸门（缺范围注入计划范围，越界直接拒绝）。这样「问精华A却查全盘」在业务查询
 * 之前就被挡住，而不是等最终文案再检查。
 *
 * <p>工具全部只读；不写库、不触发扫描、不让模型传 SQL 或自由枚举。
 * 每个工具的开始/结束事件只发一次：重复事件会让前端把同一过程画两遍。
 */
@RequiredArgsConstructor
public class EagleToolBridge {

    private final AiToolService toolService;
    private final AiRunContext context;
    private final ObjectMapper objectMapper;
    /** 路由链路才有：执行前范围约束。 */
    private final RouteExecutionPolicy policy;
    private final RouteModels.RoutePlan plan;

    /** 本轮工具轨迹，供响应里的 toolCalls 展示（不含完整数据）。 */
    private final List<Map<String, Object>> trace = new ArrayList<>();

    public EagleToolBridge(AiToolService toolService, AiRunContext context, ObjectMapper objectMapper) {
        this(toolService, context, objectMapper, null, null);
    }

    @Tool(name = "get_overview", description = "总览：指定日期/区间的评论量、好评率、差评率、PSI、负向标签和原话")
    public String getOverview(
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd，默认数据集默认日") String date,
            @ToolParam(name = "startDate", required = false, description = "区间开始 yyyy-MM-dd") String startDate,
            @ToolParam(name = "endDate", required = false, description = "区间结束 yyyy-MM-dd") String endDate,
            @ToolParam(name = "category", required = false, description = "品类名，如 护肤精华") String category) {
        return execute("get_overview", args(date, startDate, endDate, null, category, null, null, null));
    }

    @Tool(name = "get_sku_status", description = "单品状态：某商品在指定日期的评论量、差评率、负向标签、预警和原话")
    public String getSkuStatus(
            @ToolParam(name = "sku", required = true, description = "商品名或别名，如 精华A") String sku,
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd") String date,
            @ToolParam(name = "startDate", required = false, description = "区间开始") String startDate,
            @ToolParam(name = "endDate", required = false, description = "区间结束") String endDate) {
        return execute("get_sku_status", args(date, startDate, endDate, sku, null, null, null, null));
    }

    @Tool(name = "get_trend", description = "趋势：按天返回评论量、差评率、PSI 的变化，可限定商品或品类")
    public String getTrend(
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd") String date,
            @ToolParam(name = "startDate", required = false, description = "区间开始，缺省回看 7 天") String startDate,
            @ToolParam(name = "endDate", required = false, description = "区间结束") String endDate,
            @ToolParam(name = "sku", required = false, description = "商品名或别名") String sku,
            @ToolParam(name = "category", required = false, description = "品类名") String category) {
        return execute("get_trend", args(date, startDate, endDate, sku, category, null, null, null));
    }

    @Tool(name = "get_negative_reasons", description = "差评原因：负向标签条数、占比，是否分散，以及差评原话")
    public String getNegativeReasons(
            @ToolParam(name = "sku", required = false, description = "商品名或别名；不传则全盘") String sku,
            @ToolParam(name = "category", required = false, description = "品类名，如 护肤精华") String category,
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd") String date,
            @ToolParam(name = "startDate", required = false, description = "区间开始") String startDate,
            @ToolParam(name = "endDate", required = false, description = "区间结束") String endDate,
            @ToolParam(name = "limit", required = false, description = "标签条数上限，默认 5") Integer limit) {
        return execute("get_negative_reasons", args(date, startDate, endDate, sku, category, null, null, limit));
    }

    @Tool(name = "get_alerts", description = "预警：指定日期/区间内的预警目标、指标、阈值、状态")
    public String getAlerts(
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd") String date,
            @ToolParam(name = "startDate", required = false, description = "区间开始") String startDate,
            @ToolParam(name = "endDate", required = false, description = "区间结束") String endDate,
            @ToolParam(name = "sku", required = false, description = "商品名或别名") String sku,
            @ToolParam(name = "category", required = false, description = "品类名（按品类筛选预警商品）") String category) {
        return execute("get_alerts", args(date, startDate, endDate, sku, category, null, null, null));
    }

    @Tool(name = "get_sku_ranking", description = "商品排行：按差评率或差评量排序，返回名次和指标，可限定品类")
    public String getSkuRanking(
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd") String date,
            @ToolParam(name = "startDate", required = false, description = "区间开始") String startDate,
            @ToolParam(name = "endDate", required = false, description = "区间结束") String endDate,
            @ToolParam(name = "metric", required = false, description = "排序维度：badRate / badCount / psi / alertCount") String metric,
            @ToolParam(name = "category", required = false, description = "品类名") String category,
            @ToolParam(name = "limit", required = false, description = "返回条数，默认 3，最多 6") Integer limit) {
        return execute("get_sku_ranking", args(date, startDate, endDate, null, category, metric, null, limit));
    }

    @Tool(name = "get_action_playbook", description = "动作手册：按标签/商品/品类返回可执行建议及其 id、owner、优先级")
    public String getActionPlaybook(
            @ToolParam(name = "tag", required = false, description = "标签名，如 保湿体验") String tag,
            @ToolParam(name = "sku", required = false, description = "商品名或别名") String sku,
            @ToolParam(name = "category", required = false, description = "品类名") String category,
            @ToolParam(name = "date", required = false, description = "业务日期 yyyy-MM-dd") String date) {
        Map<String, Object> a = new LinkedHashMap<>();
        put(a, "tag", tag);
        put(a, "sku", sku);
        put(a, "category", category);
        put(a, "date", date);
        return execute("get_action_playbook", a);
    }

    /** 所有工具的唯一执行分支：范围闸门 → 预算 → 调用 → 证据 → 事件。串行，失败也计数。 */
    private String execute(String name, Map<String, Object> rawArguments) {
        if (context.cancelled()) {
            throw new IllegalStateException("本次请求已取消，不能再启动工具");
        }
        if (context.expired()) {
            throw new IllegalStateException("本次请求已超出 20 秒预算");
        }
        Map<String, Object> arguments = rawArguments;
        if (policy == null && context.scopeFrom() != null && context.scopeTo() != null) {
            // ① 页面范围已在 G2 确认，旧工具链不能悄悄只查窗口最后一天。
            arguments = new LinkedHashMap<>(rawArguments);
            arguments.remove("date");
            arguments.put("startDate", context.scopeFrom().toString());
            arguments.put("endDate", context.scopeTo().toString());
        }
        // 路由链路：先做范围校验与参数注入；越界请求在业务查询之前就失败。
        if (policy != null) {
            try {
                arguments = policy.validateAndNormalize(name, rawArguments, plan);
            } catch (RuntimeException e) {
                if (context.tryStartToolCall()) {
                    context.recordTool(name, rawArguments, false, "ROUTE_SCOPE_REJECTED");
                }
                trace.add(Map.of("name", name, "arguments", rawArguments, "ok", false,
                        "error", e.getClass().getSimpleName()));
                context.emit("tool_finished", Map.of("toolName", name, "ok", false,
                        "elapsedMs", 0, "reason", "ROUTE_SCOPE_REJECTED"));
                throw e;
            }
        }
        // 原子占名额：参数错误、业务失败也计数，防止模型靠重试绕过 3 次上限。
        if (!context.tryStartToolCall()) {
            context.recordTool(name, arguments, false, "TOOL_BUDGET_EXCEEDED");
            throw new IllegalStateException("业务工具调用已达上限 " + context.maxToolCalls() + " 次");
        }
        long started = System.currentTimeMillis();
        context.emit("tool_started", Map.of("toolName", name, "arguments", arguments));

        try {
            Map<String, Object> scopedArguments = arguments;
            Map<String, Object> data = com.xiaomi.eagle.ai.AiDatasetScope.withDataset(context.datasetKey(),
                    () -> toolService.invoke(name, scopedArguments));
            // 证据范围以"工具实际用的参数 + 返回里规范化的业务字段"为准：
            // 工具返回的是 windowStart/windowEnd 与规范商品名，直接抄 data.startDate 会取不到，
            // 覆盖核对就会把已查到的任务误判成未完成。
            Map<String, Object> scope = new LinkedHashMap<>();
            copyIfPresent(data, scope, "startDate");
            copyIfPresent(data, scope, "endDate");
            if (!scope.containsKey("startDate")) {
                copyIfPresent(data, scope, "windowStart", "startDate");
            }
            if (!scope.containsKey("endDate")) {
                copyIfPresent(data, scope, "windowEnd", "endDate");
            }
            copyIfPresent(data, scope, "sku");
            copyIfPresent(data, scope, "category");
            if (!scope.containsKey("sku")) {
                copyIfPresent(arguments, scope, "sku");
            }
            if (!scope.containsKey("category")) {
                copyIfPresent(arguments, scope, "category");
            }
            EvidenceBundle.EvidenceItem item = context.evidence().add(name, arguments, scope, data);

            Map<String, Object> result = new LinkedHashMap<>(data);
            // 模型只看到 evidenceId 和合法路径，用它写占位符；不改动业务字段。
            result.put("evidenceId", item.evidenceId());
            trace.add(Map.of("name", name, "arguments", arguments, "ok", true));
            context.recordTool(name, arguments, true, null);
            context.emit("tool_finished", Map.of("toolName", name, "ok", true,
                    "elapsedMs", System.currentTimeMillis() - started));

            try {
                return objectMapper.writeValueAsString(result);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("工具结果序列化失败", e);
            }
        } catch (RuntimeException e) {
            trace.add(Map.of("name", name, "arguments", arguments, "ok", false,
                    "error", e.getClass().getSimpleName()));
            context.recordTool(name, arguments, false, e.getClass().getSimpleName());
            context.emit("tool_finished", Map.of("toolName", name, "ok", false,
                    "elapsedMs", System.currentTimeMillis() - started));
            throw e;
        }
    }

    private Map<String, Object> args(String date, String startDate, String endDate, String sku,
                                     String category, String metric, String keyword, Integer limit) {
        Map<String, Object> a = new LinkedHashMap<>();
        put(a, "date", date);
        put(a, "startDate", startDate);
        put(a, "endDate", endDate);
        put(a, "sku", sku);
        put(a, "category", category);
        put(a, "metric", metric);
        put(a, "keyword", keyword);
        if (limit != null) {
            a.put("limit", limit);
        }
        return a;
    }

    private void put(Map<String, Object> map, String key, Object value) {
        if (value instanceof String s && !s.isBlank()) {
            map.put(key, s.trim());
        } else if (value != null && !(value instanceof String)) {
            map.put(key, value);
        }
    }

    private void copyIfPresent(Map<String, Object> from, Map<String, Object> to, String key) {
        if (from != null && from.containsKey(key) && from.get(key) != null) {
            to.put(key, from.get(key));
        }
    }

    /** 同义字段搬运：工具返回 windowStart/windowEnd，证据范围统一叫 startDate/endDate。 */
    private void copyIfPresent(Map<String, Object> from, Map<String, Object> to,
                               String fromKey, String toKey) {
        if (from != null && from.containsKey(fromKey) && from.get(fromKey) != null) {
            to.put(toKey, from.get(fromKey));
        }
    }

    public List<Map<String, Object>> trace() {
        return List.copyOf(trace);
    }
}
