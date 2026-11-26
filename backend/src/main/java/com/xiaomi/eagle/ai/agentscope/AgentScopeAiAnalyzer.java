package com.xiaomi.eagle.ai.agentscope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiOutputValidator;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.AiToolService;
import com.xiaomi.eagle.platform.ai.AgentAskRequest;
import com.xiaomi.eagle.platform.ai.AgentAskResponse;
import com.xiaomi.eagle.platform.ai.AiAnalyzerPort;
import com.xiaomi.eagle.platform.ai.AiAgentPort;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import com.xiaomi.eagle.platform.ai.AnswerActionDto;
import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteTask;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tool.Toolkit;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AgentScope 适配层：实现「分析说明」与「工具问答」两条能力，Python 已不再参与。
 *
 * <p>职责边界：只做提示词组装、SDK 调用、草稿校验和 DTO 映射；
 * 不负责 HTTP 响应、会话归属和数据库事务（那些在 Facade / 会话服务里）。
 * 失败一律回 UNAVAILABLE，让上层走纯 Java 规则兜底，绝不假装成功。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentScopeAiAnalyzer implements AiAnalyzerPort, AiAgentPort {

    private final AiProperties properties;
    private final AgentScopeModelFactory modelFactory;
    private final com.xiaomi.eagle.ai.prompt.AiPromptComposer promptComposer;
    private final com.xiaomi.eagle.ai.conversation.AiRunCoordinator runCoordinator;
    private final AiToolService toolService;
    private final AiOutputValidator validator;
    private final ObjectMapper objectMapper;
    /** 路由链路执行前范围闸门；旧入口不启用。 */
    private final com.xiaomi.eagle.ai.routing.RouteExecutionPolicy routePolicy;

    @Override
    public String provider() {
        return "agentscope";
    }

    @Override
    public boolean ready() {
        return modelFactory.configured();
    }

    /**
     * 兼容入口，仅供测试与脚本；生产调用必须走带 context 的重载（端口已无默认实现）。
     */
    public AnalyzeResponse analyze(AnalyzeRequest request) {
        return analyze(request, null);
    }

    @Override
    public AnalyzeResponse analyze(AnalyzeRequest request, AiRunContext context) {
        if (request == null || request.getFacts() == null || request.getFacts().isEmpty()) {
            return unavailable("NO_DATA", "facts 为空，不调用模型");
        }
        if (!ready()) {
            return unavailable("UNAVAILABLE", "未配置模型密钥");
        }
        AiRunContext ctx = context != null ? context : newContext("analyze", request.getUtterance());
        try {
            EvidenceBundle bundle = ctx.evidence();
            bundle.add("facts", Map.of("taskType", safe(request.getTaskType())),
                    scopeOf(request), request.getFacts());

            String prompt = promptComposer.composeAnalysis(ctx.config())
                    + "\n任务类型：" + safe(request.getTaskType())
                    + "\n范围：" + objectMapper.writeValueAsString(scopeOf(request))
                    + "\n补充要求：" + safe(request.getInstruction())
                    + "\nfacts(e1)：" + objectMapper.writeValueAsString(request.getFacts());

            ReActAgent agent = baseBuilder(ctx).maxIters(1).build();
            Msg result = awaitModel(ctx, agent.call(prompt, runtime(ctx)));
            AnswerDraft draft = parseDraft(result == null ? null : result.getTextContent(), ctx.requestId());
            AiOutputValidator.ValidationScope scope = scopeFor(request, bundle);
            AiOutputValidator.ValidationResult check = validator.validate(draft, bundle, scope, Set.of());
            if (!check.valid()) {
                return unavailable("UNAVAILABLE", "草稿校验失败：" + check.reasonCode());
            }
            return toAnalyzeResponse(check.rendered(), request, draft);
        } catch (Exception e) {
            if (ctx.cancelled()) {
                throw new com.xiaomi.eagle.ai.conversation.AiRunCoordinator.CancelledException("已取消");
            }
            log.warn("agentscope.analyze failed requestId={} type={}", ctx.requestId(),
                    e.getClass().getSimpleName());
            return unavailable("UNAVAILABLE", "模型调用失败");
        }
    }

    @Override
    public AgentAskResponse ask(AgentAskRequest request, AiRunContext context) {
        return ask(request, context, null);
    }

    /**
     * 带路由计划的分析入口：计划已由 Java 校验（任务、范围、日期都不可改）。
     *
     * <p>计划不为空时：工具桥接启用执行前范围闸门，提示词列出本计划允许的工具，
     * 草稿要用 taskIds 标注每句话覆盖哪个任务，校验器会拒绝未知 taskId。
     * 计划为空时行为与旧入口完全一致（固定报告入口继续走旧路径）。
     */
    public AgentAskResponse ask(AgentAskRequest request, AiRunContext context, RoutePlan plan) {
        if (request == null || !StringUtils.hasText(request.getText())) {
            return askUnavailable("UNSUPPORTED", "问题为空");
        }
        if (!ready()) {
            return askUnavailable("UNAVAILABLE", "未配置模型密钥");
        }
        AiRunContext ctx = context != null ? context : newContext("ask", request.getText());
        EagleToolBridge bridge = plan == null
                ? new EagleToolBridge(toolService, ctx, objectMapper)
                : new EagleToolBridge(toolService, ctx, objectMapper, routePolicy, plan);
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(bridge);
        String prompt = plan == null ? agentPrompt(request) : agentPrompt(request) + planPrompt(plan);
        try {
            ReActAgent agent = ReActAgent.builder()
                    .name("eagle-analyst")
                    .sysPrompt(promptComposer.composeAgent(ctx.config()))
                    .model(new GatedChatModel(modelFactory.create(ctx.config()), ctx))
                    .toolkit(toolkit)
                    .maxIters(Math.min(8, ctx.maxModelCalls() + 2))
                    .maxRetries(1)
                    .modelExecutionConfig(ExecutionConfig.builder()
                            .maxAttempts(1)
                            .timeout(Duration.ofMillis(Math.max(1000, ctx.remainingMillis())))
                            .build())
                    .toolExecutionConfig(ExecutionConfig.builder()
                            .maxAttempts(1)
                            .build())
                    .generateOptions(generateOptions(ctx))
                    .build();

            Msg result = awaitModel(ctx, agent.call(prompt, runtime(ctx)));
            AnswerDraft draft = parseDraft(result == null ? null : result.getTextContent(), ctx.requestId());
            Set<String> allowedActions = allowedActions(ctx.evidence());
            AiOutputValidator.ValidationScope scope = scopeFor(request, ctx.evidence());
            AiOutputValidator.ValidationResult check;
            Map<String, List<String>> taskEvidence = Map.of();
            if (plan == null) {
                check = validator.validate(draft, ctx.evidence(), scope, allowedActions);
            } else {
                // 路由入口：额外要求 taskIds 属于本次任务单，并汇总任务 → 证据。
                AiOutputValidator.RoutedValidation routed = validator.validateRouted(draft, ctx.evidence(),
                        scope, allowedActions, plan.tasks().stream().map(RouteTask::id).toList());
                check = routed.result();
                taskEvidence = routed.taskEvidence();
            }
            if (!check.valid()) {
                return askUnavailable("UNAVAILABLE", "草稿校验失败：" + check.reasonCode());
            }
            AgentAskResponse response = toAskResponse(check.rendered(), ctx, bridge, request, draft);
            response.setTaskEvidence(taskEvidence);
            if (plan != null) {
                TaskType primary = plan.primaryType();
                response.setIntent(primary == null ? response.getIntent() : primary.name());
            }
            return response;
        } catch (Exception e) {
            if (ctx.cancelled()) {
                throw new com.xiaomi.eagle.ai.conversation.AiRunCoordinator.CancelledException("已取消");
            }
            log.warn("agentscope.ask failed requestId={} type={}", ctx.requestId(),
                    e.getClass().getSimpleName());
            return askUnavailable("UNAVAILABLE", "模型调用失败");
        }
    }

    /**
     * 受控等待模型结果：把订阅保存成 Disposable，取消时可真正 dispose；
     * 剩余预算不足时直接返回 null，不再额外赠送 1 秒。
     */
    private Msg awaitModel(AiRunContext ctx, Mono<Msg> mono) {
        long remaining = ctx.modelRemainingMillis();
        if (remaining <= 0 || ctx.cancelled()) {
            return null;
        }
        AtomicReference<Msg> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Disposable disposable = mono.subscribe(result::set, e -> {
            error.set(e);
            latch.countDown();
        }, latch::countDown);
        AutoCloseable hook = ctx.onCancel(disposable::dispose);
        try {
            if (!latch.await(Math.max(1, remaining), TimeUnit.MILLISECONDS)) {
                disposable.dispose();
                log.warn("agentscope.model timeout requestId={} remainingMs={}", ctx.requestId(), remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            disposable.dispose();
        } finally {
            try {
                hook.close();
            } catch (Exception ignored) {
                // 注销回调失败不影响结果
            }
        }
        if (error.get() != null) {
            if (ctx.cancelled()) {
                throw new com.xiaomi.eagle.ai.conversation.AiRunCoordinator.CancelledException("已取消");
            }
            log.warn("agentscope.model error requestId={} type={}", ctx.requestId(),
                    error.get().getClass().getSimpleName());
            return null;
        }
        return result.get();
    }

    /**
     * 生成校验 scope：商品目录来自 Java 商品列表（含别名），日期来自本轮请求基准日，
     * 风险下限按「出现安全类标签即 high」的既有业务规则计算。
     */
    private AiOutputValidator.ValidationScope scopeFor(AgentAskRequest request, EvidenceBundle bundle) {
        Map<String, String> aliases = new LinkedHashMap<>();
        if (request.getProducts() != null) {
            for (AgentAskRequest.ProductRef p : request.getProducts()) {
                if (p == null) {
                    continue;
                }
                String canonical = StringUtils.hasText(p.getSkuName()) ? p.getSkuName() : p.getExternalSkuId();
                if (!StringUtils.hasText(canonical)) {
                    continue;
                }
                aliases.put(canonical, canonical);
                if (StringUtils.hasText(p.getExternalSkuId())) {
                    aliases.put(p.getExternalSkuId(), canonical);
                }
                if (p.getAliases() != null) {
                    for (String alias : p.getAliases()) {
                        if (StringUtils.hasText(alias)) {
                            aliases.put(alias.trim(), canonical);
                        }
                    }
                }
                for (String shortName : shortNames(canonical)) {
                    aliases.put(shortName, canonical);
                }
            }
        }
        Set<String> dates = new LinkedHashSet<>();
        if (StringUtils.hasText(request.getDate())) {
            dates.add(request.getDate().trim());
        }
        return AiOutputValidator.ValidationScope.of(aliases, dates, minimumRisk(bundle));
    }

    /** 分析说明入口：facts 已由 Java 算好，商品目录只能来自 scope.sku。 */
    private AiOutputValidator.ValidationScope scopeFor(AnalyzeRequest request, EvidenceBundle bundle) {
        Map<String, String> aliases = new LinkedHashMap<>();
        Set<String> dates = new LinkedHashSet<>();
        if (request.getScope() != null) {
            String sku = request.getScope().getSku();
            if (StringUtils.hasText(sku)) {
                aliases.put(sku, sku);
                for (String shortName : shortNames(sku)) {
                    aliases.put(shortName, sku);
                }
            }
            if (StringUtils.hasText(request.getScope().getStartDate())) {
                dates.add(request.getScope().getStartDate());
            }
            if (StringUtils.hasText(request.getScope().getEndDate())) {
                dates.add(request.getScope().getEndDate());
            }
        }
        return AiOutputValidator.ValidationScope.of(aliases, dates, minimumRisk(bundle));
    }

    /** 商品简称：去掉「演示」「护肤」等前缀，仅用于识别模型写法。 */
    private List<String> shortNames(String canonical) {
        List<String> out = new ArrayList<>();
        String s = canonical.replace("演示", "").replace("护肤", "").trim();
        if (StringUtils.hasText(s) && !s.equals(canonical)) {
            out.add(s);
        }
        return out;
    }

    /** 风险下限：证据里出现安全类词就不得低于 high；其余交给原业务规则。 */
    private String minimumRisk(EvidenceBundle bundle) {
        StringBuilder sb = new StringBuilder();
        for (EvidenceBundle.EvidenceItem item : bundle.items()) {
            Object tags = item.data().get("negativeTags");
            if (tags != null) {
                sb.append(tags);
            }
            Object quotes = item.data().get("quotes");
            if (quotes != null) {
                sb.append(quotes);
            }
        }
        String evidenceText = sb.toString();
        for (String term : List.of("过敏", "刺痛", "泛红", "红肿", "瘙痒")) {
            if (evidenceText.contains(term)) {
                return "high";
            }
        }
        return null;
    }

    /**
     * 解析模型返回的 JSON 草稿：允许 ```json 围栏和前后说明文字，其他情况一律判空。
     * 不在这里做「修 JSON」式的二次付费重试，解析失败就交给规则兜底。
     */
    private AnswerDraft parseDraft(String raw, String requestId) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        int fence = text.indexOf("```");
        if (fence >= 0) {
            int start = text.indexOf('\n', fence);
            int end = text.indexOf("```", fence + 3);
            if (start > 0 && end > start) {
                text = text.substring(start + 1, end).trim();
            }
        }
        int first = text.indexOf('{');
        int last = text.lastIndexOf('}');
        if (first < 0 || last <= first) {
            return null;
        }
        try {
            return objectMapper.readValue(text.substring(first, last + 1), AnswerDraft.class);
        } catch (Exception e) {
            // 只记错误分类与请求号，不落原始草稿，避免模型输出或用户问题进日志。
            log.warn("agentscope.draft parse failed requestId={} type={}", requestId,
                    e.getClass().getSimpleName());
            return null;
        }
    }

    private ReActAgent.Builder baseBuilder(AiRunContext ctx) {
        return ReActAgent.builder()
                .name("eagle-analyst")
                .sysPrompt(promptComposer.composeAnalysis(ctx.config()))
                .model(new GatedChatModel(modelFactory.create(ctx.config()), ctx))
                .maxRetries(1)
                .modelExecutionConfig(ExecutionConfig.builder()
                        .maxAttempts(1)
                        .timeout(Duration.ofMillis(Math.max(1000, ctx.remainingMillis())))
                        .build())
                .generateOptions(generateOptions(ctx));
    }

    /** 采样温度与输出上限来自本请求快照；没有快照时退回本地默认，不再硬编码 0。 */
    private GenerateOptions generateOptions(AiRunContext ctx) {
        com.xiaomi.eagle.ai.prompt.AiRuntimeSettings runtime = ctx.runtime();
        double temperature = runtime == null ? properties.getTemperature() : runtime.temperature();
        int maxTokens = runtime == null ? properties.getMaxOutputTokens() : runtime.maxOutputTokens();
        return GenerateOptions.builder().temperature(temperature).maxTokens(maxTokens)
                .stream(false).build();
    }

    private RuntimeContext runtime(AiRunContext ctx) {
        return RuntimeContext.builder()
                .sessionId(ctx.sessionId() == null ? ctx.requestId() : ctx.sessionId())
                .userId(ctx.ownerId())
                .build();
    }

    /** 兼容入口的上下文也走协调器，确保同样拿到快照与受控预算。 */
    private AiRunContext newContext(String kind, String text) {
        return runCoordinator.newContext(kind + "-" + System.nanoTime(), "system", null,
                System.currentTimeMillis(), null);
    }

    private String agentPrompt(AgentAskRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户问题：").append(request.getText()).append('\n');
        sb.append("基准日：").append(safe(request.getDate())).append('\n');
        if (request.getDataset() != null) {
            sb.append("数据集范围：").append(safe(request.getDataset().getStartDate()))
                    .append(" ~ ").append(safe(request.getDataset().getEndDate()))
                    .append("；默认扫描日：").append(safe(request.getDataset().getDefaultScanDate())).append('\n');
        }
        if (request.getCategories() != null && !request.getCategories().isEmpty()) {
            sb.append("可选品类：").append(String.join("、", request.getCategories())).append('\n');
        }
        if (request.getProducts() != null && !request.getProducts().isEmpty()) {
            sb.append("可选商品（只能使用这些名字/别名）：");
            List<String> names = new ArrayList<>();
            // ① 使用完整的已授权商品目录，避免第 31 个以后的商品被误认为不存在。
            request.getProducts().forEach(p -> {
                String name = StringUtils.hasText(p.getSkuName()) ? p.getSkuName() : p.getExternalSkuId();
                if (StringUtils.hasText(name)) {
                    names.add(name);
                }
            });
            sb.append(String.join("、", names)).append('\n');
        }
        sb.append("要求：").append(StringUtils.hasText(request.getInstruction())
                ? request.getInstruction() : AgentAskRequest.DEFAULT_INSTRUCTION).append('\n');
        sb.append("""
                请先调用必要工具（最多 3 次），再输出结构化草稿。
                结论、依据、影响中的数字必须用占位符引用本轮工具结果，例如 {{e1:/today/badRate}}。
                回答用中文，150-250 字；不要寒暄，不要提及内部字段名，不要输出评论 ID。
                """);
        return sb.toString();
    }

    /**
     * 本计划的任务说明：任务 id、类型、允许的工具、已校验范围与 taskIds 要求。
     * 与系统提示词分开拼接，便于测试直接断言「计划确实进了模型输入」。
     */
    String planPrompt(RoutePlan plan) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n【本次任务单（Java 已校验，不可更改）】\n");
        for (RouteTask task : plan.tasks()) {
            sb.append("- ").append(task.id()).append(' ').append(task.type().name())
                    .append("（").append(task.type().label()).append("）：只允许调用 ")
                    .append(task.type().tool()).append('\n');
        }
        sb.append("范围：");
        switch (plan.scope().scopeKind()) {
            case SKU -> sb.append("商品 ").append(plan.scope().canonicalSku());
            case CATEGORY -> sb.append("品类 ").append(plan.scope().canonicalCategory());
            default -> sb.append("全盘");
        }
        sb.append("；时间 ").append(plan.scope().startDate()).append(" ~ ").append(plan.scope().endDate())
                .append("（依据 ").append(plan.scope().dateBasis()).append("）\n");
        sb.append("要求：\n");
        sb.append("1. 只能调用上面列出的工具；范围与日期由 Java 注入，不要传入不同商品/品类/日期。\n");
        sb.append("2. 每个任务至少一条依据句与一条结论覆盖，并在 claim 的 taskIds 里写对应任务 id。\n");
        sb.append("3. taskIds 只能写 ").append(plan.tasks().stream().map(RouteTask::id).toList())
                .append(" 中的值；不得编造任务。\n");
        return sb.toString();
    }

    private AnalyzeResponse toAnalyzeResponse(AiOutputValidator.Rendered r, AnalyzeRequest request,
                                              AnswerDraft draft) {
        List<String> points = new ArrayList<>(r.evidence());
        List<String> actions = new ArrayList<>(r.actionIds());
        return AnalyzeResponse.builder()
                .provider("agentscope")
                .status("OK")
                .headline(r.conclusion())
                .conclusion(r.conclusion())
                .points(points)
                .evidence(points)
                .causes(r.causes())
                .impact(r.impact())
                .riskLevel(r.riskLevel())
                .disclaimer("AI 生成，仅供参考；数字来自统计接口，不替代人工判断。")
                .build();
    }

    private AgentAskResponse toAskResponse(AiOutputValidator.Rendered r, AiRunContext ctx,
                                           EagleToolBridge bridge, AgentAskRequest request,
                                           AnswerDraft draft) {
        AgentAskResponse out = new AgentAskResponse();
        out.setProvider("agentscope");
        out.setStatus(r.status());
        out.setIntent(draft == null ? null : draft.getIntent());
        out.setConclusion(r.conclusion());
        out.setHeadline(r.conclusion());
        out.setPoints(r.evidence());
        out.setEvidence(r.evidence());
        out.setCauses(r.causes());
        out.setImpact(r.impact());
        out.setRiskLevel(r.riskLevel());
        out.setActions(actions(r.actionIds(), ctx.evidence()));
        out.setMetrics(ctx.evidence().lastMetrics());
        out.setQuotes(quotes(ctx.evidence()));
        out.setSources(sources(ctx.evidence()));
        out.setToolCalls(toolCalls(bridge));
        out.setFacts(facts(ctx.evidence()));
        out.setCorrected(false);
        out.setDisclaimer("AI 生成，仅供参考；数字来自统计接口，不替代人工判断。");
        return out;
    }

    /** 从证据里收集手册动作；只回 Java 有的字段，不凭模型补文案。 */
    private List<AnswerActionDto> actions(List<String> ids, EvidenceBundle evidence) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Map<String, AnswerActionDto> pool = new LinkedHashMap<>();
        for (EvidenceBundle.EvidenceItem item : evidence.items()) {
            Object actions = item.data().get("actions");
            if (actions instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> map) {
                        AnswerActionDto dto = new AnswerActionDto();
                        dto.setActionId(str(map.get("actionId")));
                        dto.setOwner(str(map.get("owner")));
                        dto.setPriority(str(map.get("priority")));
                        dto.setText(str(map.get("text")));
                        dto.setLayer(str(map.get("layer")));
                        dto.setLayerLabel(str(map.get("layerLabel")));
                        dto.setCategoryId(str(map.get("categoryId")));
                        dto.setCategoryName(str(map.get("categoryName")));
                        dto.setTitle(str(map.get("title")));
                        dto.setTriggerReason(str(map.get("triggerReason")));
                        dto.setWatchMetric(str(map.get("watchMetric")));
                        dto.setExpectedEffect(str(map.get("expectedEffect")));
                        dto.setRiskNote(str(map.get("riskNote")));
                        if (dto.getActionId() != null) {
                            pool.putIfAbsent(dto.getActionId(), dto);
                        }
                    }
                }
            }
        }
        List<AnswerActionDto> out = new ArrayList<>();
        for (String id : ids) {
            AnswerActionDto dto = pool.get(id);
            if (dto != null) {
                out.add(dto);
            }
        }
        return out;
    }

    private Set<String> allowedActions(EvidenceBundle evidence) {
        Set<String> ids = new LinkedHashSet<>();
        for (EvidenceBundle.EvidenceItem item : evidence.items()) {
            if (!"get_action_playbook".equals(item.tool())) {
                continue;
            }
            Object actions = item.data().get("actions");
            if (actions instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> map && map.get("actionId") != null) {
                        ids.add(String.valueOf(map.get("actionId")));
                    }
                }
            }
        }
        return ids;
    }

    private List<AiDemoModels.Quote> quotes(EvidenceBundle evidence) {
        List<AiDemoModels.Quote> list = new ArrayList<>();
        for (EvidenceBundle.EvidenceItem item : evidence.items()) {
            Object quotes = item.data().get("quotes");
            if (quotes instanceof List<?> rows) {
                for (Object o : rows) {
                    if (!(o instanceof Map<?, ?> map)) {
                        continue;
                    }
                    list.add(AiDemoModels.Quote.builder()
                            .id(map.get("id") instanceof Number n ? n.longValue() : null)
                            .productTitle(str(map.get("productTitle")))
                            .sentimentLabel(str(map.get("sentimentLabel")))
                            .content(str(map.get("content")))
                            .commentDate(str(map.get("commentDate")))
                            .tagName(str(map.get("tagName")))
                            .build());
                }
            }
        }
        return list.size() > 3 ? list.subList(0, 3) : list;
    }

    private List<AiDemoModels.Source> sources(EvidenceBundle evidence) {
        List<AiDemoModels.Source> list = new ArrayList<>();
        for (EvidenceBundle.EvidenceItem item : evidence.items()) {
            Map<String, Object> query = new LinkedHashMap<>(item.arguments());
            list.add(AiDemoModels.Source.builder().api("tool:" + item.tool()).query(query).build());
        }
        return list;
    }

    private List<AgentAskResponse.ToolCall> toolCalls(EagleToolBridge bridge) {
        List<AgentAskResponse.ToolCall> calls = new ArrayList<>();
        for (Map<String, Object> row : bridge.trace()) {
            AgentAskResponse.ToolCall call = new AgentAskResponse.ToolCall();
            call.setName(str(row.get("name")));
            Object args = row.get("arguments");
            if (args instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((k, v) -> copy.put(String.valueOf(k), v));
                call.setArguments(copy);
            }
            call.setOk(Boolean.TRUE.equals(row.get("ok")));
            calls.add(call);
        }
        return calls;
    }

    /** 旧的 facts 合并字段：仅供上层数字白名单校验，不再回前端。 */
    private Map<String, Object> facts(EvidenceBundle evidence) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("evidence", evidence.asList());
        facts.put("today", evidence.lastMetrics());
        return facts;
    }

    private Map<String, Object> scopeOf(AnalyzeRequest request) {
        Map<String, Object> scope = new LinkedHashMap<>();
        if (request.getScope() != null) {
            scope.put("startDate", request.getScope().getStartDate());
            scope.put("endDate", request.getScope().getEndDate());
            scope.put("sku", request.getScope().getSku());
            scope.put("questionId", request.getScope().getQuestionId());
            scope.put("category", request.getScope().getCategory());
        }
        return scope;
    }

    private AnalyzeResponse unavailable(String status, String error) {
        return AnalyzeResponse.builder().provider("agentscope").status(status).error(error).build();
    }

    private AgentAskResponse askUnavailable(String status, String error) {
        AgentAskResponse out = new AgentAskResponse();
        out.setProvider("agentscope");
        out.setStatus(status);
        out.setError(error);
        return out;
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
