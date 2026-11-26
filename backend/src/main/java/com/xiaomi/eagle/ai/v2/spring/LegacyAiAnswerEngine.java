package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiDemoService;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatGateway;
import com.xiaomi.eagle.ai.routing.RouteModels;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 既有问答引擎适配：迁移链路优先，不支持时回落原引擎（与原 controller 行为一致）。
 *
 * <p>这里不产生第二套 Agent：一次请求只调用一次，工具轮次与预算都在既有引擎内部完成。
 * SSE 事件由内核统一发布，本类只负责把 NlResponse 拆成「模型正文」和「Java 可信数据」。
 */
@Component
public class LegacyAiAnswerEngine implements AiAnswerEngine {

    private final MigratedChatGateway migratedChatGateway;
    private final AiDemoService aiDemoService;
    private final AiConversationService conversationService;
    private final ObjectMapper objectMapper;

    public LegacyAiAnswerEngine(MigratedChatGateway migratedChatGateway, AiDemoService aiDemoService,
                                AiConversationService conversationService, ObjectMapper objectMapper) {
        this.migratedChatGateway = migratedChatGateway;
        this.aiDemoService = aiDemoService;
        this.conversationService = conversationService;
        this.objectMapper = objectMapper;
    }

    @Override
    public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request, AiRunContext context,
                                          AiExecutionState state) {
        AiDemoModels.AskContext askContext = parseContext(request.contextJson());
        // 把 G2 冻结的窗口/平台塞进上下文：旧引擎的意图解析会按它覆盖自己算出来的范围，
        // 这样「规则取数」与「L6 指标」查的是同一天同一批平台。
        if (request.pinned()) {
            if (askContext == null) {
                askContext = new AiDemoModels.AskContext();
            }
            askContext.setFrom(request.pinnedFrom());
            askContext.setTo(request.pinnedTo());
            if (request.pinnedPlatforms() != null && !request.pinnedPlatforms().isEmpty()) {
                askContext.setPlatforms(request.pinnedPlatforms());
            }
        }
        LocalDate date = request.pinned() ? request.pinnedTo() : request.businessDate();
        // lambda 里要用，必须是 final 引用（上面为了补 from/to 可能重建过上下文）
        final AiDemoModels.AskContext effectiveContext = askContext;
        Optional<AiDemoModels.NlResponse> migrated = migratedChatGateway.execute(request.question(), date,
                effectiveContext, request.history(), context, request.sessionId());
        AiDemoModels.NlResponse response = migrated.orElseGet(() -> aiDemoService.nlAsk(request.question(),
                date, effectiveContext, request.history(), context,
                conversationService.pendingRoute(request.sessionId())));
        Map<String, Object> raw = objectMapper.convertValue(response, new TypeReference<Map<String, Object>>() {
        });

        Set<String> taskIds = new LinkedHashSet<>();
        if (response.getIntent() != null && !response.getIntent().isBlank()) {
            taskIds.add(response.getIntent());
        }
        List<String> evidenceIds = new ArrayList<>();
        if (response.getTaskEvidence() != null) {
            response.getTaskEvidence().values().forEach(ids -> {
                if (ids != null) {
                    evidenceIds.addAll(ids);
                }
            });
        }
        Set<String> allowed = collectNumbers(raw);
        AiV2Models.NarrativeDraft narrative = new AiV2Models.NarrativeDraft(
                response.getAnswerText() == null ? "" : response.getAnswerText(),
                response.getConclusion() == null ? response.getHeadline() : response.getConclusion(),
                response.getProvider() == null ? "rule" : response.getProvider(),
                Set.of(), taskIds, null, List.of());
        return new AiV2Models.EngineAnswer(narrative,
                response.getProvider() == null ? "rule" : response.getProvider(),
                response.getIntent(), raw, taskIds, evidenceIds, response.getMetrics(),
                response.getChartData() == null ? List.of() : List.of(response.getChartData()),
                allowed, List.of(), List.of(), null,
                raw.get("resultVersion") == null ? null : String.valueOf(raw.get("resultVersion")),
                response.getModelError(),
                // 声明「我按这个窗口取数」，G4 会拿它和 G2 冻结的窗口核对后再决定图表/证据能否交付
                request.pinned() ? request.pinnedFrom() : null,
                request.pinned() ? request.pinnedTo() : null);
    }

    private AiDemoModels.AskContext parseContext(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            return objectMapper.treeToValue(node, AiDemoModels.AskContext.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** 从 Java 组装的结果里收集所有可信数字，供 G4 核对（模型正文不得超出这个集合）。 */
    private Set<String> collectNumbers(Map<String, Object> raw) {
        List<Object> values = new ArrayList<>();
        collectNumbers(raw, values);
        return AnswerGate.allowedOf(values.toArray());
    }

    private void collectNumbers(Object value, List<Object> out) {
        if (value == null) {
            return;
        }
        if (value instanceof Number) {
            out.add(value);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(item -> collectNumbers(item, out));
        } else if (value instanceof Iterable<?> iterable) {
            iterable.forEach(item -> collectNumbers(item, out));
        }
    }

    /** 供调试：把路由视图压缩成可读摘要（不落库）。 */
    public static Map<String, Object> routeSummary(RouteModels.RouteView view) {
        Map<String, Object> summary = new LinkedHashMap<>();
        if (view != null) {
            summary.put("decision", view.decision());
            summary.put("coverage", view.coverage());
            summary.put("source", view.source());
            summary.put("tasks", view.tasks());
        }
        return summary;
    }
}
