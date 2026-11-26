package com.xiaomi.eagle.ai.routing;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.routing.RouteModels.Decision;
import com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteDraft;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteInput;
import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteSource;
import com.xiaomi.eagle.ai.routing.RouteModels.Scope;
import com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import com.xiaomi.eagle.ai.routing.RouteModels.TimeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TimeSpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 路由编排：模型优先、规则兜底、合并待澄清范围、发阶段事件。
 *
 * <p>一次自然语言请求只在这里决定"要不要执行、执行什么范围"：
 * 模型输出必须过 {@link RoutePlanValidator}，失败则用 {@link RuleRouteResolver} 的确定性结果；
 * 规则也说不清就返回澄清，绝不为了出结果而猜一个范围。
 *
 * <p>事件只包含公开范围与任务摘要（route_started / route_resolved），不含用户全文或提示词。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RoutingService {

    private final RouterAgent routerAgent;
    private final RuleRouteResolver ruleResolver;
    private final RoutePlanValidator validator;
    private final RouterPromptProvider promptProvider;

    public RoutePlan route(RouteInput input, AiRunContext ctx) {
        String text = input.text() == null ? "" : input.text().trim();
        // 用户明确取消上一轮待补充问题：清空 pending，本轮不执行任何查询。
        if (RouteTextSignals.cancelPending(text)) {
            RoutePlan cleared = new RoutePlan(promptProvider.version(), Decision.UNSUPPORTED, List.of(),
                    Scope.unresolved(), List.of(), "PENDING_CLEARED",
                    "已取消上一个没说完的问题。你可以直接提出新的分析需求，例如「今天哪个商品差评最严重」。",
                    RouteSource.RULE, 0);
            emitResolved(ctx, cleared);
            return cleared;
        }
        RouteSource source;
        RouteDraft draft;
        String fallbackReason = null;
        if (modelAllowed(ctx)) {
            ctx.emit("route_started", Map.of("routerVersion", promptProvider.version(),
                    "model", true));
            try {
                draft = routerAgent.classify(input, ctx);
                source = RouteSource.MODEL;
            } catch (RouterAgent.RouteUnavailableException e) {
                if ("CANCELLED".equals(e.reasonCode())) {
                    throw new AiRunCoordinator.CancelledException("已取消");
                }
                log.info("router.fallback requestId={} reason={}", ctx.requestId(), e.reasonCode());
                draft = ruleResolver.draftOf(input);
                source = RouteSource.RULE_FALLBACK;
                fallbackReason = e.reasonCode();
            }
        } else {
            ctx.emit("route_started", Map.of("routerVersion", promptProvider.version(),
                    "model", false));
            draft = ruleResolver.draftOf(input);
            source = RouteSource.RULE;
        }
        RouteDraft merged = mergePending(draft, input);
        RoutePlan plan = validator.validate(merged, input);
        plan = withSource(plan, source, fallbackReason);
        emitResolved(ctx, plan);
        return plan;
    }

    /** 只有快照允许时才打模型：provider=rule / agentEnabled=false / 无 key 都是 0 次模型调用。 */
    private boolean modelAllowed(AiRunContext ctx) {
        AiRuntimeSettings runtime = ctx.runtime();
        if (runtime == null || !runtime.agentEnabled() || !"agentscope".equals(runtime.provider())) {
            return false;
        }
        return routerAgent.ready() && routerAgent.budgetMs(ctx) > 0;
    }

    /**
     * 待澄清合并：只补用户没说、但上一轮已确认的字段。
     * 用户这轮说了新任务/新范围就以本轮为准——避免旧计划污染新话题。
     */
    RouteDraft mergePending(RouteDraft draft, RouteInput input) {
        PendingRoute pending = input.pending();
        if (pending == null || pending.plan() == null || !pending.plan().ready()) {
            return draft;
        }
        RoutePlan previous = pending.plan();
        List<TaskType> tasks = draft.tasks().isEmpty() ? previous.types() : draft.tasks();
        ScopeKind scopeKind = draft.scopeKind();
        String skuRef = draft.skuRef();
        String categoryRef = draft.categoryRef();
        if (scopeKind == ScopeKind.UNRESOLVED) {
            scopeKind = previous.scope().scopeKind();
            skuRef = previous.scope().canonicalSku();
            categoryRef = previous.scope().canonicalCategory();
        }
        TimeSpec time = draft.time();
        if (time == null || time.kind() == TimeKind.DEFAULT) {
            // 保留 DEFAULT：校验器会优先继承上一轮已确认的日期，并把依据标成 INHERITED。
            time = new TimeSpec(TimeKind.DEFAULT, null, null);
        }
        Decision decision = draft.decision();
        if (decision != Decision.UNSUPPORTED && (!tasks.isEmpty() || scopeKind != ScopeKind.UNRESOLVED)) {
            decision = Decision.READY;
        }
        return new RouteDraft(decision, tasks, scopeKind, skuRef, categoryRef, time,
                draft.missingFields(), null);
    }

    private RoutePlan withSource(RoutePlan plan, RouteSource source, String fallbackReason) {
        String reason = plan.reasonCode() == null ? fallbackReason : plan.reasonCode();
        return new RoutePlan(plan.routerVersion(), plan.decision(), plan.tasks(), plan.scope(),
                plan.missingFields(), reason, plan.clarificationQuestion(), source, plan.requestedTaskCount());
    }

    private void emitResolved(AiRunContext ctx, RoutePlan plan) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("routerVersion", plan.routerVersion());
        payload.put("decision", plan.decision().name());
        payload.put("source", plan.routeSource().name());
        payload.put("tasks", plan.types().stream().map(Enum::name).toList());
        payload.put("scopeKind", plan.scope().scopeKind().name());
        payload.put("startDate", plan.scope().startDate() == null ? null : plan.scope().startDate().toString());
        payload.put("endDate", plan.scope().endDate() == null ? null : plan.scope().endDate().toString());
        payload.put("reasonCode", plan.reasonCode());
        // 已取消就不再推送阶段事件：取消之后前端只应看到终态，避免"取消后又冒出一条进度"。
        if (ctx != null && !ctx.cancelled()) {
            ctx.emit("route_resolved", payload);
        }
    }

    /** 对外 route 视图：只含公开范围/任务状态，不含提示词、证据正文或模型推理。 */
    public static RouteModels.RouteView view(RoutePlan plan, RouteModels.RouteCoverage coverage) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("scopeKind", plan.scope().scopeKind().name());
        scope.put("sku", plan.scope().canonicalSku());
        scope.put("category", plan.scope().canonicalCategory());
        scope.put("productId", plan.scope().productId());
        scope.put("startDate", plan.scope().startDate() == null ? null : plan.scope().startDate().toString());
        scope.put("endDate", plan.scope().endDate() == null ? null : plan.scope().endDate().toString());
        scope.put("dateBasis", plan.scope().dateBasis());
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (RouteModels.RouteTask task : plan.tasks()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", task.id());
            row.put("type", task.type().name());
            RouteModels.TaskState state = RouteModels.TaskState.NOT_COMPLETED;
            List<String> evidenceIds = List.of();
            if (coverage != null) {
                for (RouteModels.TaskCoverage item : coverage.tasks()) {
                    if (item.id().equals(task.id())) {
                        state = item.state();
                        evidenceIds = item.evidenceIds();
                    }
                }
            }
            row.put("state", state.name());
            row.put("evidenceIds", evidenceIds);
            tasks.add(row);
        }
        return new RouteModels.RouteView(plan.routerVersion(), plan.decision().name(),
                plan.routeSource().name(), scope, tasks,
                coverage == null ? null : coverage.coverage().name(),
                plan.clarificationQuestion(),
                plan.missingFields().stream().map(Enum::name).toList(), plan.reasonCode());
    }
}
