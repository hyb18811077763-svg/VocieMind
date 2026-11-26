package com.xiaomi.eagle.ai.migratedchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.AnalysisResult;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.FactRef;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Status;
import io.agentscope.core.tool.Toolkit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分析：ReAct 智能体按计划调工具，最后通过 finalize_answer 提交结论。
 *
 * <p>来源包 {@code AnalysisService} 的等价实现。三条硬规则：
 * <ul>
 *   <li>模型没提交 finalize 也不算「成功」——结果状态由门禁判定，不看模型自评；</li>
 *   <li>取数结果以 {@link MigratedToolResultStore} 为准，模型文案只作为结论文本；</li>
 *   <li>取消/超时直接返回，不再尝试第二次调用（第二次一定也超预算）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MigratedAnalysisService {

    private final MigratedChatAgent agent;
    private final MigratedChatPrompts prompts;
    private final MigratedChatProperties properties;
    private final MigratedRoutePlanBuilder planBuilder;
    private final MigratedToolGate gate;
    private final MigratedConditionEvaluator conditionEvaluator;
    private final ObjectMapper objectMapper;
    private final com.xiaomi.eagle.ai.AiFactsService factsService;
    private final com.xiaomi.eagle.service.StatisticsService statisticsService;
    private final com.xiaomi.eagle.service.CommentService commentService;
    private final com.xiaomi.eagle.repository.CommentRepository commentRepository;

    /** 一次分析的结果：工具会话（含审计）与门禁前的原始分析结果。 */
    public record Outcome(MigratedToolSession session, AnalysisResult result) {
    }

    public Outcome analyze(RoutePlan plan, String question, String history, AiRunContext ctx) {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedToolSession session = new MigratedToolSession(plan, ctx, gate, store, objectMapper,
                properties, conditionEvaluator);
        String prompt = MigratedChatPrompts.ANALYSIS
                .replace("%TODAY%", java.time.LocalDate.now().toString())
                .replace("%TASK%", prompts.taskOf(plan.template()))
                .replace("%SCOPE%", planBuilder.describe(plan.scope()))
                .replace("%MAX_CALLS%", String.valueOf(plan.budget().maxToolCalls()))
                .replace("%HISTORY%", StringUtils.hasText(history) ? history : "无")
                .replace("%QUESTION%", question);
        String datasetRange = plan.scope().start() + "~" + plan.scope().end();
        prompt = prompt.replace("%DATASET_RANGE%", datasetRange);

        MigratedAgentToolbox toolbox = new MigratedAgentToolbox(session, factsService, statisticsService,
                commentService, commentRepository, properties);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(toolbox);

        boolean finished = false;
        try {
            finished = agent.callAgent("eagle-migrated-analyst", prompt, question, toolkit, ctx,
                    Math.min(plan.budget().totalTimeoutMs(), properties.getAnalysisTimeoutMs()));
        } catch (RuntimeException e) {
            log.warn("migrated-chat.analysis failed requestId={} type={}", ctx.requestId(),
                    e.getClass().getSimpleName());
        }

        // 条件任务：模型可能压根没试原因工具，这里补一次判定，交付记录才不会缺项。
        if (plan.template() == MigratedChatModels.Template.TREND_THEN_REASONS
                && "CONDITIONAL".equals(String.valueOf(plan.conditionRules().get("reasonMode")))
                && store.reasonCondition() == null) {
            store.reasonCondition(conditionEvaluator.evaluateReason(plan, store));
            if (!store.tags().isEmpty() && store.reasonCondition().verdict()
                    != MigratedChatModels.ConditionVerdict.TRUE) {
                // 原因数据是在条件成立前就取到的：不能展示，记说明并从结果里剔除。
                store.clearTags();
                store.note("tags", store.reasonCondition().reason());
            }
        }

        // 是否「完成」只看有没有提交结论：finalize 已调用就不能再挂「模型未完成」的限制，
        // 否则用户会看到一个自相矛盾的答案（结论完整 + 提示分析没完成）。
        boolean finalized = store.finalized();
        List<String> limitations = new ArrayList<>();
        Object coverage = plan.conditionRules().get("coverageLimitations");
        if (coverage instanceof List<?> notes) {
            notes.forEach(n -> {
                if (n != null && !String.valueOf(n).isBlank()) {
                    limitations.add(String.valueOf(n));
                }
            });
        }
        if (!finalized) {
            limitations.add(finished
                    ? "模型未提交结论，以下结果由取数结果生成"
                    : "模型未完成本次分析，以下结果来自已完成的工具取数");
        }
        if (!store.hasAnyFact()) {
            Status status = finished ? Status.NO_DATA : Status.FAILED;
            return new Outcome(session, new AnalysisResult(status, Map.of(), Map.of(), List.of(), List.of(),
                    store.observations(), limitations, List.of(), "", "no-fact"));
        }
        Map<String, Object> metrics = new LinkedHashMap<>(store.metrics());
        Map<String, Object> draft = store.finalDraft();
        List<Map<String, Object>> evidence = store.evidence();
        // 模型自己报的 PARTIAL 要尊重：它通常意味着某个维度没取到（例如标签分布被拒），
        // 强行改成 OK 会让门禁和页面都以为数据完整。
        Status status = finalized ? statusOf(stringOf(draft.get("status"))) : Status.PARTIAL;
        List<FactRef> refs = new ArrayList<>();
        for (Map<String, Object> row : evidence) {
            Object id = row.get("id");
            if (id != null) {
                refs.add(new FactRef("review", String.valueOf(id), String.valueOf(row.get("sku"))));
            }
        }
        return new Outcome(session, new AnalysisResult(status, metrics, store.chart(),
                store.ranking(), evidence, store.observations(), limitations, refs,
                stringOf(draft.get("answer")), "analyzed"));
    }

    private Status statusOf(String raw) {
        if (!StringUtils.hasText(raw)) {
            return Status.OK;
        }
        try {
            return Status.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return Status.OK;
        }
    }

    private String stringOf(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
