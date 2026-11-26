package com.xiaomi.eagle.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * V2 执行内核：G2 固定范围 → G3 单轮执行 → G4 五道校验 → 持久化 → 终态事件。
 *
 * <p>执行顺序固定，任何一步失败都不能「先发成功再补写库」：
 * <ol>
 *   <li>G2：授权 + sku 解析 + QueryContext 冻结；缺参直接以候选收尾（不调模型、不调工具）；</li>
 *   <li>G3：单次引擎调用，预算/取消/deadline 在 {@link AiExecutionState} 里原子预占；</li>
 *   <li>G4：结构 → 覆盖 → 口径 → 证据 → 条件结论；失败先用统计结果确定性纠正一次；</li>
 *   <li>写 ASSISTANT 消息与运行记录成功后，才追加 completed 事件。</li>
 * </ol>
 *
 * <p>取消与成功竞态：store 的条件迁移是唯一裁判。取消先到 → sink.complete 返回 false，
 * 不再发 completed；成功先到 → 取消接口看到终态直接返回现状。
 */
@Slf4j
public class AiExecutionKernel {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final long DEFAULT_MODEL_BUDGET_MS = 20_000L;
    private static final long DEFAULT_REQUEST_BUDGET_MS = 25_000L;
    private static final int DEFAULT_MAX_TOOLS = 3;
    private static final int DEFAULT_MAX_MODELS = 4;

    private final AiRequestStore store;
    private final AiEventJournal journal;
    private final AiResultSink sink;
    private final AiAnswerEngine engine;
    private final AiFactsAssembler factsAssembler;
    private final RouteScopeGate routeGate;
    private final AnswerGate answerGate;
    private final AiRouteDraftStore drafts;
    private final AiConfigPinner pinner;
    private final AiActiveRunRegistry registry;
    private final Supplier<Instant> clock;
    private final Duration draftTtl;
    private final int maxCorrections;

    public AiExecutionKernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                             AiAnswerEngine engine, AiFactsAssembler factsAssembler, RouteScopeGate routeGate,
                             AnswerGate answerGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                             AiActiveRunRegistry registry, Supplier<Instant> clock) {
        this(store, journal, sink, engine, factsAssembler, routeGate, answerGate, drafts, pinner, registry,
                clock, Duration.ofMinutes(15), 1);
    }

    public AiExecutionKernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                             AiAnswerEngine engine, AiFactsAssembler factsAssembler, RouteScopeGate routeGate,
                             AnswerGate answerGate, AiRouteDraftStore drafts, AiConfigPinner pinner,
                             AiActiveRunRegistry registry, Supplier<Instant> clock, Duration draftTtl,
                             int maxCorrections) {
        this.store = store;
        this.journal = journal;
        this.sink = sink;
        this.engine = engine;
        this.factsAssembler = factsAssembler;
        this.routeGate = routeGate;
        this.answerGate = answerGate;
        this.drafts = drafts;
        this.pinner = pinner;
        this.registry = registry;
        this.clock = clock == null ? Instant::now : clock;
        this.draftTtl = draftTtl == null ? Duration.ofMinutes(15) : draftTtl;
        this.maxCorrections = Math.max(1, maxCorrections);
    }

    /** 只在 RUNNING 状态执行；PENDING 必须先由执行器 CAS 抢到。 */
    public void execute(String id) {
        AiRequestRecord record = store.findById(id).orElse(null);
        if (record == null || !AiRequestStatus.RUNNING.name().equals(record.getStatus())) {
            return;
        }
        AiConfigSnapshot snapshot = pinner == null ? null : pinner.resolve(record.getSnapshotVersion());
        AiRuntimeSettings runtime = snapshot == null ? null : snapshot.runtimeSettings();
        long modelBudget = runtime == null ? DEFAULT_MODEL_BUDGET_MS : runtime.modelBudgetMs();
        long requestBudget = runtime == null ? DEFAULT_REQUEST_BUDGET_MS : runtime.requestTimeoutMs();
        int maxTools = runtime == null ? DEFAULT_MAX_TOOLS : runtime.maxToolCalls();
        int maxModels = runtime == null ? DEFAULT_MAX_MODELS : runtime.maxModelCalls();

        AiRunContext context = new AiRunContext(record.getRequestId(), record.getOwnerHash(),
                record.getSessionId(),
                record.getStartedAt() == null ? System.currentTimeMillis() : record.getStartedAt().toEpochMilli(),
                modelBudget, requestBudget, maxTools, maxModels,
                data -> publish(record, data), snapshot);
        AiExecutionState state = new AiExecutionState(context);
        if (registry != null) {
            registry.register(record.getOwnerHash(), record.getRequestId(), record.getSessionId(), context);
        }
        try {
            sink.appendUserMessage(record, snapshot);
            context.emit("started", startedPayload(record, snapshot, state));
            runWork(record, context, state);
        } catch (RuntimeException e) {
            if (context.cancelled()) {
                finishCancelled(record, context, state, context.cancelReason());
            } else {
                log.warn("ai.v2 failed requestId={} type={} msg={}", record.getRequestId(),
                        e.getClass().getSimpleName(), e.getMessage());
                finishFailed(record, context, state, codeOf(e), messageOf(e));
            }
        } finally {
            if (registry != null) {
                registry.remove(record.getOwnerHash(), record.getRequestId());
            }
        }
    }

    // ------------------------------------------------------------------ 主管线

    private void runWork(AiRequestRecord record, AiRunContext context, AiExecutionState state) {
        AiV2Models.RouteIntent intent = RouteHints.decode(record.getRouteHintJson(), record);
        AiV2Models.RouteGateResult gate = routeGate.pin(intent, record.getRequestId());
        if (!gate.ok()) {
            if (gate.clarification()) {
                finishClarification(record, context, state, intent, gate.rejection());
            } else {
                finishFailed(record, context, state, gate.rejection().code(), gate.rejection().message());
            }
            return;
        }
        AiV2Models.PinnedRoute route = gate.route();
        context.pinDatasetKey(route.datasetKey());
        context.pinWindow(route.startDate(), route.endDate());
        context.emit("route_resolved", routePayload(route));

        if (!state.usable()) {
            finishCancelled(record, context, state, state.blockReason());
            return;
        }

        // 把 G2 冻结的窗口/平台一起交给引擎：旧引擎会自己再解析一次问句，
        // 不把冻结值传下去，图表与证据就会落在另一个范围上（指标是 L6 的、图是别的窗口的）。
        AiV2Models.EngineRequest request = new AiV2Models.EngineRequest(record.getRequestId(),
                record.getOwnerHash(), record.getSessionId(), record.getQuestion(),
                parseDate(record.getBusinessDate()), record.getContextJson(),
                sink.history(record.getSessionId(), context.runtime()),
                route.startDate(), route.endDate(),
                route.intent() == null ? List.of() : route.intent().platforms());
        AiV2Models.EngineAnswer answer = engine.answer(request, context, state);

        if (context.cancelled()) {
            finishCancelled(record, context, state, context.cancelReason());
            return;
        }
        if (context.requestRemainingMillis() <= 0) {
            finishFailed(record, context, state, "DEADLINE_EXCEEDED", "执行超过本次请求预算");
            return;
        }
        if (answer == null) {
            finishFailed(record, context, state, "EMPTY_ANSWER", "问答引擎未返回结果");
            return;
        }

        AiV2Models.TrustedFacts facts = factsAssembler.assemble(route, answer, state, context);
        if (facts.missingData().contains(AnswerGate.ENGINE_SCOPE_STALE)) {
            // 旧引擎的正文、图表、证据出自别的范围/版本：整段丢掉，只交付 L6 能证明的字段。
            // 保留旧正文会同时出现「8 条」和「0 条评论」两种说法。
            AiV2Models.NarrativeDraft rebuilt = AnswerGate.rebuild(facts);
            answer = answer.withNarrative(rebuilt).withAnswer(l6OnlyAnswer(facts, rebuilt));
        }
        AiV2Models.GateReport report = answerGate.check(route, facts, answer.narrative());
        boolean corrected = false;
        for (int i = 0; i < maxCorrections && !report.passed(); i++) {
            AiV2Models.NarrativeDraft fixed = answerGate.correct(facts, answer.narrative());
            answer = answer.withNarrative(fixed);
            report = answerGate.check(route, facts, fixed);
            corrected = true;
        }
        boolean degraded = !report.passed();
        if (degraded) {
            context.emit("gate_failed", gatePayload(report, corrected));
        }
        Map<String, Object> payload = successPayload(record, answer, facts, report, corrected, degraded,
                context, state);
        boolean written = sink.complete(record, payload, textOf(answer), extraOf(answer, context, state));
        if (!written) {
            // 已被取消/删除抢占：不发 completed，终态以取消那条为准。
            finishCancelled(record, context, state, "RUN_ALREADY_FINAL");
            return;
        }
        boolean finished = store.finish(record.getId(), AiRequestStatus.SUCCEEDED.name(), null, null,
                writeJson(payload), context.modelCalls(), context.toolCalls(), clock.get());
        if (!finished) {
            journal.appendTerminal(record.getId(), record.getSessionId(), "cancelled",
                    cancelledPayload("RUN_ALREADY_FINAL", "请求已被取消"));
            return;
        }
        journal.appendTerminal(record.getId(), record.getSessionId(), "completed",
                completedPayload(payload, context, state));
    }

    // ------------------------------------------------------------------ 终态

    /** 缺参/候选不唯一：本轮以「需要补充参数」结束，不消耗模型与工具预算。 */
    private void finishClarification(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                                     AiV2Models.RouteIntent intent, AiV2Models.Rejection rejection) {
        Instant now = clock.get();
        AiV2Models.ClarificationDraft saved = drafts.save(new AiV2Models.ClarificationDraft(
                UUID.randomUUID().toString(), record.getSessionId(), 1L, record.getQuestion(), intent,
                List.of(rejection.code()), rejection.candidates(), 0, now, now.plus(draftTtl)));

        Map<String, Object> clarification = new LinkedHashMap<>();
        clarification.put("draftId", saved.draftId());
        clarification.put("version", saved.version());
        clarification.put("expiresAt", saved.expiresAt() == null ? null : saved.expiresAt().toString());
        clarification.put("missingFields", saved.missingFields());
        clarification.put("candidates", saved.candidates());
        clarification.put("message", rejection.message());

        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("status", "NEEDS_CLARIFICATION");
        answer.put("answerText", rejection.message());
        answer.put("conclusion", rejection.message());
        answer.put("candidates", saved.candidates());
        answer.put("clarification", clarification);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", record.getRequestId());
        payload.put("sessionId", record.getSessionId());
        payload.put("answer", answer);
        payload.put("clarification", clarification);
        payload.put("provider", "java-g2");
        payload.put("fallbackReason", "CLARIFICATION");
        payload.put("status", "NEEDS_CLARIFICATION");
        payload.put("modelCalls", 0);
        payload.put("toolCalls", 0);
        payload.put("configVersion", record.getSnapshotVersion());

        boolean written = sink.complete(record, payload, rejection.message(), extraOf(null, context, state));
        if (!written) {
            finishCancelled(record, context, state, "RUN_ALREADY_FINAL");
            return;
        }
        boolean finished = store.finish(record.getId(), AiRequestStatus.SUCCEEDED.name(), null,
                "NEEDS_CLARIFICATION", writeJson(payload), 0, 0, clock.get());
        if (!finished) {
            journal.appendTerminal(record.getId(), record.getSessionId(), "cancelled",
                    cancelledPayload("RUN_ALREADY_FINAL", "请求已被取消"));
            return;
        }
        context.emit("clarification_required", clarification);
        journal.appendTerminal(record.getId(), record.getSessionId(), "completed",
                completedPayload(payload, context, state));
    }

    private void finishFailed(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                              String code, String message) {
        String errorCode = code == null || code.isBlank() ? "AI_FAILED" : code;
        String errorMessage = message == null || message.isBlank() ? "问答执行失败" : message;
        sink.finish(record, AiRequestStatus.FAILED.name(), errorCode, errorMessage);
        boolean finished = store.finish(record.getId(), AiRequestStatus.FAILED.name(), errorCode, errorMessage,
                null, context.modelCalls(), context.toolCalls(), clock.get());
        if (!finished) {
            journal.appendTerminal(record.getId(), record.getSessionId(), "cancelled",
                    cancelledPayload("RUN_ALREADY_FINAL", "请求已被取消"));
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", errorCode);
        payload.put("message", errorMessage);
        payload.put("retriable", !"INTERRUPTED".equals(errorCode));
        payload.put("modelCalls", context.modelCalls());
        payload.put("toolCalls", context.toolCalls());
        journal.appendTerminal(record.getId(), record.getSessionId(), "failed", payload);
    }

    private void finishCancelled(AiRequestRecord record, AiRunContext context, AiExecutionState state,
                                 String reason) {
        String description = reason == null ? "已取消" : reason;
        sink.finish(record, AiRequestStatus.CANCELLED.name(), "CANCELLED", description);
        store.finish(record.getId(), AiRequestStatus.CANCELLED.name(), "CANCELLED", description, null,
                context.modelCalls(), context.toolCalls(), clock.get());
        journal.appendTerminal(record.getId(), record.getSessionId(), "cancelled",
                cancelledPayload("CANCELLED", description));
    }

    // ------------------------------------------------------------------ 事件与负载

    private void publish(AiRequestRecord record, Map<String, Object> data) {
        Object event = data.get("event");
        if (event == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>(data);
        payload.remove("event");
        payload.remove("seq");
        journal.append(record.getId(), record.getSessionId(), String.valueOf(event), payload);
    }

    private Map<String, Object> startedPayload(AiRequestRecord record, AiConfigSnapshot snapshot,
                                               AiExecutionState state) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("state", AiRequestStatus.RUNNING.name());
        payload.put("configVersion", record.getSnapshotVersion());
        payload.put("promptsSource", snapshot == null ? "LOCAL_FALLBACK" : snapshot.promptsSource());
        payload.put("provider", snapshot == null || snapshot.runtimeSettings() == null ? "unknown"
                : snapshot.runtimeSettings().provider());
        payload.put("maxToolCalls", state.maxToolCalls());
        payload.put("maxModelCalls", state.maxModelCalls());
        payload.put("requestBudgetMs", state.remainingMillis());
        return payload;
    }

    private Map<String, Object> routePayload(AiV2Models.PinnedRoute route) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("datasetKey", route.datasetKey());
        payload.put("skus", route.skus());
        payload.put("task", route.intent() == null ? null : route.intent().task());
        payload.put("startDate", route.startDate() == null ? null : route.startDate().toString());
        payload.put("endDate", route.endDate() == null ? null : route.endDate().toString());
        payload.put("platforms", route.intent() == null ? List.of() : route.intent().platforms());
        payload.put("timezone", com.xiaomi.eagle.query.QueryContext.ZONE.getId());
        payload.put("confirmed", true);
        payload.put("contextPinned", route.pinnedContext());
        payload.put("metricContractVersion", route.metricContractVersion());
        payload.put("policyVersion", route.policyVersion());
        payload.put("fingerprint", route.fingerprint());
        return payload;
    }

    private Map<String, Object> successPayload(AiRequestRecord record, AiV2Models.EngineAnswer answer,
                                               AiV2Models.TrustedFacts facts, AiV2Models.GateReport report,
                                               boolean corrected, boolean degraded, AiRunContext context,
                                               AiExecutionState state) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", record.getRequestId());
        payload.put("sessionId", record.getSessionId());
        Map<String, Object> answerView = new LinkedHashMap<>(answer.answer());
        // 回答体里的 metrics 必须是权威值：真机事故就是 answer.metrics.totalComments=0
        // 与同一 SKU 的 L6 T=1 一起返回，前端读到哪个都能自相矛盾。
        if (facts != null && facts.metrics() != null && !facts.metrics().isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>();
            Object raw = answerView.get("metrics");
            if (raw instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> merged.put(String.valueOf(key), value));
            }
            merged.putAll(facts.metrics());
            answerView.put("metrics", merged);
        }
        // 降级必须写在回答体里：前端只看 answer 也能看到「这份不是可信交付，缺什么」
        answerView.put("degraded", degraded);
        if (degraded) {
            answerView.put("missingItems", report == null ? List.of() : report.missingItems());
        }
        payload.put("answer", answerView);
        payload.put("provider", answer.provider());
        payload.put("fallbackReason", answer.fallbackReason());
        payload.put("status", answer.status());
        payload.put("modelCalls", context.modelCalls());
        payload.put("toolCalls", context.toolCalls());
        payload.put("configVersion", record.getSnapshotVersion());
        // 后端确认范围随回答一起下发：前端「已确认范围」读这里，不靠提交前的筛选值猜
        if (facts != null && facts.route() != null && facts.route().pinnedContext()) {
            payload.put("scope", routePayload(facts.route()));
        }
        payload.put("trusted", trustedPayload(facts));
        payload.put("gate", gatePayload(report, corrected));
        payload.put("degraded", degraded);
        payload.put("conditionals", conditionPayloads(facts, state));
        return payload;
    }

    private Map<String, Object> trustedPayload(AiV2Models.TrustedFacts facts) {
        Map<String, Object> trusted = new LinkedHashMap<>();
        if (facts == null) {
            return trusted;
        }
        trusted.put("metrics", facts.metrics());
        trusted.put("chartSeries", facts.chartSeries());
        trusted.put("evidenceIds", facts.evidenceIds());
        trusted.put("metricContractVersion", facts.metricContractVersion());
        trusted.put("policyVersion", facts.policyVersion());
        trusted.put("resultVersion", facts.resultVersion());
        trusted.put("missingData", facts.missingData());
        // 契约覆盖旧引擎的字段清单：谁被改了、原值多少、契约给了什么，一起留痕
        trusted.put("metricContractOverride", facts.metricOverrides());
        // 数字来源必须一眼可见：没冻结 QueryContext 时只有旧引擎的估计值，不能叫可信
        trusted.put("source", facts.route() != null && facts.route().pinnedContext() ? "L6" : "LEGACY_ENGINE");
        return trusted;
    }

    private Map<String, Object> gatePayload(AiV2Models.GateReport report, boolean corrected) {
        Map<String, Object> gate = new LinkedHashMap<>();
        if (report == null) {
            return gate;
        }
        gate.put("passed", report.passed());
        gate.put("missingItems", report.missingItems());
        gate.put("checks", report.checks());
        gate.put("corrected", corrected);
        gate.put("degraded", !report.passed());
        return gate;
    }

    private List<Map<String, Object>> conditionPayloads(AiV2Models.TrustedFacts facts, AiExecutionState state) {
        Map<String, AiV2Models.ConditionalOutcome> merged = new LinkedHashMap<>();
        if (facts != null) {
            for (AiV2Models.ConditionalOutcome outcome : facts.conditionals()) {
                merged.put(outcome.ruleId(), outcome);
            }
        }
        for (AiV2Models.ConditionalOutcome outcome : state.conditionals()) {
            merged.putIfAbsent(outcome.ruleId(), outcome);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (AiV2Models.ConditionalOutcome outcome : merged.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ruleId", outcome.ruleId());
            item.put("verdict", outcome.verdict());
            item.put("reason", outcome.reason());
            item.put("policyVersion", outcome.policyVersion());
            item.put("details", outcome.details());
            out.add(item);
        }
        return out;
    }

    private Map<String, Object> completedPayload(Map<String, Object> payload, AiRunContext context,
                                                 AiExecutionState state) {
        Map<String, Object> data = new LinkedHashMap<>(payload);
        data.put("modelCalls", context.modelCalls());
        data.put("toolCalls", context.toolCalls());
        data.put("elapsedMs", state == null ? 0 : elapsed(context));
        data.put("toolTrace", context.toolTrace());
        return data;
    }

    private Map<String, Object> cancelledPayload(String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        return payload;
    }

    private Map<String, Object> extraOf(AiV2Models.EngineAnswer answer, AiRunContext context,
                                        AiExecutionState state) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("provider", answer == null ? "java-g2" : answer.provider());
        extra.put("modelCalls", context.modelCalls());
        extra.put("toolCalls", context.toolCalls());
        extra.put("toolTrace", context.toolTrace());
        extra.put("elapsedMs", elapsed(context));
        extra.put("configVersion", context.config() == null ? null : context.config().effectiveConfigVersion());
        extra.put("fallbackReason", answer == null ? "CLARIFICATION" : answer.fallbackReason());
        extra.put("conditionals", conditionPayloads(null, state));
        return extra;
    }

    /**
     * 只保留 L6 能证明的字段：旧引擎的 metrics/evidence/quotes/points/causes 全部不带。
     * 时间窗用冻结范围（含首尾自然日），与前端「已确认范围」一致。
     */
    private Map<String, Object> l6OnlyAnswer(AiV2Models.TrustedFacts facts, AiV2Models.NarrativeDraft narrative) {
        Map<String, Object> answer = new LinkedHashMap<>();
        AiV2Models.PinnedRoute route = facts == null ? null : facts.route();
        AiV2Models.RouteIntent intent = route == null ? null : route.intent();
        answer.put("answerText", narrative == null ? "" : narrative.text());
        answer.put("conclusion", "");
        answer.put("status", "OK");
        answer.put("provider", "l6");
        answer.put("metrics", facts == null ? Map.of() : facts.metrics());
        // 必须写字符串：内核的 MAPPER 没装 JavaTimeModule，塞 LocalDate 会让整份 payload 序列化失败
        answer.put("windowStart", intent == null || intent.startDate() == null ? null
                : intent.startDate().toString());
        answer.put("windowEnd", intent == null || intent.endDate() == null ? null
                : intent.endDate().toString());
        answer.put("metricContractVersion", facts == null ? null : facts.metricContractVersion());
        answer.put("resultVersion", facts == null ? null : facts.resultVersion());
        answer.put("legacyDropped", true);
        answer.put("legacyDroppedReason", AnswerGate.ENGINE_SCOPE_STALE);
        answer.put("evidence", Map.of("skipped", true, "reason", AnswerGate.ENGINE_SCOPE_STALE));
        answer.put("quotes", List.of());
        answer.put("points", List.of());
        return answer;
    }

    private String textOf(AiV2Models.EngineAnswer answer) {
        if (answer.narrative() != null && !answer.narrative().text().isBlank()) {
            return answer.narrative().text();
        }
        Object text = answer.answer().get("answerText");
        return text == null ? "" : String.valueOf(text);
    }

    private long elapsed(AiRunContext context) {
        return Math.max(0, System.currentTimeMillis() - context.startedAtMillis());
    }

    private String writeJson(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            // 序列化失败绝不能落一个「SUCCEEDED + 空 answer」：那样前端拿到的是一片空白，
            // 用户以为没有问题、其实答案被吞了。这里退化成显式可解释的最小载荷。
            log.warn("ai.v2 payload 序列化失败: {}", e.getMessage());
            Map<String, Object> fallback = new LinkedHashMap<>();
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("answerText", "回答已生成但无法序列化，请重试；如持续失败请联系维护者");
            answer.put("status", "DEGRADED");
            answer.put("degraded", true);
            answer.put("degradedReason", "PAYLOAD_SERIALIZATION_FAILED");
            fallback.put("answer", answer);
            fallback.put("degraded", true);
            try {
                return MAPPER.writeValueAsString(fallback);
            } catch (Exception ignored) {
                return "{\"degraded\":true,\"answer\":{\"answerText\":\"回答无法序列化\"}}";
            }
        }
    }

    private String codeOf(RuntimeException e) {
        if (e instanceof com.xiaomi.eagle.common.BusinessException business) {
            return "AI_" + business.getCode();
        }
        return "AI_FAILED";
    }

    private String messageOf(RuntimeException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? "问答执行失败" : message;
    }

    private java.time.LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return java.time.LocalDate.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 对外只读的 KPI：测试与运维都从这里读，不复制一套计数逻辑。 */
    public Map<String, Object> snapshot(AiExecutionState state) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        if (state != null) {
            snapshot.putAll(state.snapshot());
        }
        return snapshot;
    }

    /** 保留给上层做「本轮涉及哪些任务」的解释，避免重复解析 route hint。 */
    public Set<String> tasksOf(AiRequestRecord record) {
        AiV2Models.RouteIntent intent = RouteHints.decode(record.getRouteHintJson(), record);
        Set<String> tasks = new LinkedHashSet<>();
        if (intent.task() != null) {
            tasks.add(intent.task());
        }
        return tasks;
    }
}
