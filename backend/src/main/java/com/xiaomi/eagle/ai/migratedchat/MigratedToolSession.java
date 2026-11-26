package com.xiaomi.eagle.ai.migratedchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Condition;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ConditionVerdict;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Observation;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolCallRecord;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 工具会话：一次问答内所有工具调用的唯一出口。
 *
 * <p>来源包 {@code ToolSession} 的等价实现，把「门禁 → 条件 → 预算 → 执行 → 审计 → 过程事件」
 * 六件事收在一处。工具方法只负责取数和把结果写进结果仓库，不再自己判断预算。
 *
 * <p>三条硬约束：
 * <ul>
 *   <li>工具失败不抛给模型：模型看到异常文本会反复重试同一调用，把预算耗光；统一返回结构化错误。</li>
 *   <li>超时单列状态 {@code TIMEOUT}：取「请求剩余时间」与「工具上限」的较小值；
 *       超时后让结果仓库作废该次写入，迟到结果不得覆盖已完成/已取消的回答。</li>
 *   <li>结论只允许提交一次：已 finalize 或已取消后，后续工具调用一律拒绝。</li>
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
public class MigratedToolSession {

    private final RoutePlan plan;
    private final AiRunContext ctx;
    private final MigratedToolGate gate;
    private final MigratedToolResultStore store;
    private final ObjectMapper objectMapper;
    private final MigratedChatProperties properties;
    private final MigratedConditionEvaluator conditionEvaluator;
    private final List<ToolCallRecord> records = new ArrayList<>();
    /** 本次工具的真实取数来源：由作用域内是否真的发过 ES 查询决定，默认关系库。 */
    private String dataSource = "RDB";

    public RoutePlan plan() {
        return plan;
    }

    public MigratedToolResultStore store() {
        return store;
    }

    public List<ToolCallRecord> records() {
        return records;
    }

    /** 工具真正执行：返回给模型的 JSON 文本。 */
    public String execute(ToolName tool, Map<String, Object> rawArguments,
                          Function<Map<String, Object>, Map<String, Object>> body,
                          Function<Map<String, Object>, Observation> observationBuilder) {
        long started = System.currentTimeMillis();
        if (ctx.cancelled()) {
            throw new MigratedToolException("CANCELLED", "本次请求已取消");
        }
        if (store.finalized()) {
            // 结论已提交，任何后续取数都不该再改答案。
            record(tool, "REJECTED", started, "ANSWER_FINALIZED", rawArguments);
            store.note(tool.wireName(), "结论已提交，后续取数不再执行");
            return error("ANSWER_FINALIZED", "结论已提交，不能再取数");
        }
        if (ctx.expired() || remainingMs() <= 0) {
            record(tool, "REJECTED", started, "TIME_BUDGET_EXCEEDED", rawArguments);
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "reason", "TIME_BUDGET_EXCEEDED"));
            return error("TIME_BUDGET_EXCEEDED", "本次请求已超出时间预算，不能再取数");
        }
        // 条件任务：条件不成立或判不了时，原因工具不执行，并留下逐项说明。
        Condition blocked = reasonBlocked(tool, started, rawArguments);
        if (blocked != null) {
            String status = blocked.verdict() == ConditionVerdict.FALSE ? "SKIPPED" : "NOT_TRIGGERED";
            record(tool, status, started, blocked.reason(), rawArguments);
            ctx.recordTool(tool.wireName(), rawArguments == null ? Map.of() : rawArguments, false,
                    blocked.verdict().name());
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "reason", status));
            return error("REASON_NOT_TRIGGERED", blocked.reason());
        }
        Map<String, Object> args;
        try {
            args = gate.normalize(tool, rawArguments, plan);
        } catch (MigratedToolException e) {
            record(tool, "REJECTED", started, e.reasonCode(), rawArguments);
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "reason", e.reasonCode()));
            ctx.recordTool(tool.wireName(), rawArguments == null ? Map.of() : rawArguments, false,
                    e.reasonCode());
            return error(e.reasonCode(), e.getMessage());
        }
        if (tool != ToolName.FINALIZE_ANSWER && !ctx.tryStartToolCall()) {
            record(tool, "REJECTED", started, "TOOL_BUDGET_EXCEEDED", args);
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "reason", "TOOL_BUDGET_EXCEEDED"));
            return error("TOOL_BUDGET_EXCEEDED", "工具调用次数已达上限，请用已有数据收尾");
        }
        ctx.emit("tool_started", Map.of("toolName", tool.wireName(), "arguments", brief(args)));

        // 单工具时长 = min(工具上限, 请求剩余时间)。剩余太少时直接拒绝，不白起线程。
        long slice = Math.min(plan.budget().toolTimeoutMs(), remainingMs());
        if (slice < Math.max(1, properties.getMinToolSliceMs())) {
            record(tool, "REJECTED", started, "TIME_BUDGET_EXCEEDED", args);
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "reason", "TIME_BUDGET_EXCEEDED"));
            return error("TIME_BUDGET_EXCEEDED", "本次请求剩余时间不足，不能再取数");
        }
        // 在调用线程执行：JPA 的 EntityManager 与事务是线程绑定的，换线程会读不到未提交的数据。
        // 截止时间用「执行后核对」保证：超过 min(工具上限, 请求剩余) 的结果一律作废，按 TIMEOUT 返回。
        long deadline = started + slice;
        MigratedToolResultStore.Checkpoint checkpoint = store.checkpoint();
        Map<String, Object> data;
        try {
            // AgentScope 的工具回调可能不在提交任务的线程上执行；在这里显式绑定 AI 来源，
            // 否则 eagle.search.es.read.ai 与「谁在读」的判断都会失效，静默回落关系库。
            dataSource = "RDB";
            java.util.concurrent.atomic.AtomicBoolean usedEs = new java.util.concurrent.atomic.AtomicBoolean(false);
            data = com.xiaomi.eagle.search.es.ReviewReadScope.with(
                    com.xiaomi.eagle.search.es.ReviewReadScope.Source.AI, () -> {
                        com.xiaomi.eagle.search.es.ReviewReadScope.resetEsUsed();
                        Map<String, Object> result = body.apply(args);
                        usedEs.set(com.xiaomi.eagle.search.es.ReviewReadScope.esUsed());
                        return result;
                    });
            dataSource = usedEs.get() ? "ES" : "RDB";
        } catch (MigratedToolException e) {
            long elapsed = System.currentTimeMillis() - started;
            record(tool, "FAILED", started, e.reasonCode(), args);
            ctx.recordTool(tool.wireName(), brief(args), false, e.reasonCode());
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "elapsedMs", elapsed, "reason", e.reasonCode()));
            return error(e.reasonCode(), "该工具本次不可用，请换一种取数方式或直接说明数据限制");
        } catch (RuntimeException e) {
            long elapsed = System.currentTimeMillis() - started;
            record(tool, "FAILED", started, "TOOL_FAILED", args);
            ctx.recordTool(tool.wireName(), brief(args), false, "TOOL_FAILED");
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "elapsedMs", elapsed, "reason", "TOOL_FAILED"));
            log.warn("migrated-chat.tool failed tool={} type={}", tool.wireName(),
                    e.getClass().getSimpleName());
            return error("TOOL_FAILED", "该工具本次不可用，请换一种取数方式或直接说明数据限制");
        }
        if (System.currentTimeMillis() > deadline || ctx.cancelled()) {
            // 迟到结果（或已取消）不能进入结果仓库，避免覆盖已完成/已取消的回答。
            store.invalidate();
            store.rollback(checkpoint);
            store.note(tool.wireName(), "工具超时（> " + slice + "ms）");
            record(tool, ctx.cancelled() ? "CANCELLED" : "TIMEOUT", started,
                    ctx.cancelled() ? "CANCELLED" : "TOOL_TIMEOUT", args);
            ctx.recordTool(tool.wireName(), brief(args), false,
                    ctx.cancelled() ? "CANCELLED" : "TOOL_TIMEOUT");
            ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", false,
                    "reason", ctx.cancelled() ? "CANCELLED" : "TOOL_TIMEOUT"));
            return error(ctx.cancelled() ? "CANCELLED" : "TOOL_TIMEOUT",
                    "该工具未在时限内返回，请用已有数据收尾");
        }

        Observation observation = observationBuilder == null ? null : observationBuilder.apply(data);
        if (observation != null) {
            store.addObservation(observation);
        }
        store.markTool(tool.wireName());
        store.recordScope(tool.wireName(), scopeOf(args, data));
        long elapsed = System.currentTimeMillis() - started;
        record(tool, "OK", started, null, args);
        ctx.recordTool(tool.wireName(), brief(args), true, null);
        ctx.emit("tool_finished", Map.of("toolName", tool.wireName(), "ok", true, "elapsedMs", elapsed));
        Map<String, Object> result = new LinkedHashMap<>(data);
        if (observation != null) {
            result.put("summary", observation.text());
        }
        try {
            return objectMapper.writeValueAsString(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "{\"error\":\"SERIALIZE_FAILED\"}";
        }
    }

    /** finalize_answer 不走业务预算，但要审计：结论提交次数也是排查线索。 */
    public boolean finalize(Map<String, Object> draft) {
        long started = System.currentTimeMillis();
        boolean accepted = store.finalize(draft);
        record(ToolName.FINALIZE_ANSWER, accepted ? "OK" : "DUPLICATE", started,
                accepted ? null : "ALREADY_FINALIZED", Map.of("status", draft.get("status")));
        ctx.emit("tool_finished", Map.of("toolName", ToolName.FINALIZE_ANSWER.wireName(),
                "ok", accepted, "elapsedMs", 0));
        return accepted;
    }

    /**
     * 条件任务的放行判断：只有「先看趋势、恶化再查原因」且本轮工具是原因类工具时才检查。
     *
     * @return null 表示放行；否则返回本次判定，调用方据此记 SKIPPED / NOT_TRIGGERED
     */
    private Condition reasonBlocked(ToolName tool, long started, Map<String, Object> rawArguments) {
        if (tool != ToolName.TAG_BREAKDOWN || plan.template() != Template.TREND_THEN_REASONS
                || !"CONDITIONAL".equals(String.valueOf(plan.conditionRules().get("reasonMode")))) {
            return null;
        }
        Condition condition = store.reasonCondition();
        // 上一轮判了 UNKNOWN 但对比数据是这一轮才取到的：重新判一次，否则条件永远卡在未知。
        boolean retry = condition != null && condition.verdict() == ConditionVerdict.UNKNOWN
                && store.metricDetail().containsKey("comparison");
        if (condition == null || retry) {
            condition = conditionEvaluator.evaluateReason(plan, store);
            store.reasonCondition(condition);
        }
        if (condition.verdict() == ConditionVerdict.TRUE) {
            return null;
        }
        store.note("tags", condition.reason());
        return condition;
    }

    /** 真实执行范围写进结果仓库：门禁核对「说查了 7 天」和「实际查了 7 天」。 */
    private Map<String, Object> scopeOf(Map<String, Object> args, Map<String, Object> data) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("startDate", args.get("startDate"));
        scope.put("endDate", args.get("endDate"));
        scope.put("baselineStart", args.get("baselineStart"));
        scope.put("baselineEnd", args.get("baselineEnd"));
        scope.put("sku", args.get("sku"));
        scope.put("category", args.get("category"));
        scope.put("elapsedMs", null);
        if (data != null) {
            Object rows = data.get("rows");
            if (rows instanceof List<?> list) {
                scope.put("rows", list.size());
            }
            Object matched = data.get("matchedTotal");
            if (matched != null) {
                scope.put("matchedTotal", matched);
            }
            Object points = data.get("points");
            if (points != null) {
                scope.put("points", points);
            }
            Object negativeTotal = data.get("negativeTotal");
            if (negativeTotal != null) {
                scope.put("negativeTotal", negativeTotal);
            }
        }
        return scope;
    }

    private long remainingMs() {
        try {
            return Math.max(0L, ctx.remainingMillis());
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private void record(ToolName tool, String status, long started, String reason,
                        Map<String, Object> arguments) {
        records.add(new ToolCallRecord(tool.wireName(), status,
                Math.max(0, System.currentTimeMillis() - started), reason, brief(arguments), dataSource()));
    }

    /**
     * 记录本次取数的真实来源。
     *
     * <p>ES 打开 AI 读开关时来源为 AI；未打开或索引不可用时回落关系库，这里如实写 RDB，
     * 避免「以为在查 ES，实际读的是库」。
     */
    private String dataSource() {
        return dataSource;
    }

    /** 审计里只留参数摘要：完整参数可能带用户原话片段，日志和运行记录不需要。 */
    private Map<String, Object> brief(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> brief = new LinkedHashMap<>();
        arguments.forEach((k, v) -> {
            if (v == null) {
                return;
            }
            String text = String.valueOf(v);
            brief.put(k, text.length() > 80 ? text.substring(0, 80) + "…" : text);
        });
        return brief;
    }

    private String error(String code, String message) {
        try {
            return objectMapper.writeValueAsString(Map.of("error", code, "message", message));
        } catch (Exception e) {
            return "{\"error\":\"" + code + "\"}";
        }
    }
}
