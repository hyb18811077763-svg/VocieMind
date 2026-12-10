package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.agentscope.GatedChatModel;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * VoiceMind V2.1 AgentScope 2.0.4 原生 {@link HarnessAgent} 两阶段运行工厂：
 * <ul>
 *   <li><b>阶段一（规划草案）</b>：创建禁用全部内置系统工具与子 Agent 能力的受限 {@link HarnessAgent}，
 *       配合 {@link G3AgentScopeMiddleware#forStage1Draft} 保证 0 业务工具调用、0 子 Agent 启动；</li>
 *   <li><b>阶段二（受控分发执行）</b>：在独立的执行阶段 {@link HarnessAgent} 实例上挂载原生 {@code AgentSpawnTool}
 *       专家注册表（{@code data_agent / evidence_agent / inspection_agent / action_agent}）与
 *       {@link HarnessControllerToolbox}，强制同步委托（{@code CTX_FORCE_SYNC=true}），
 *       叶子专家与主控共用同一份 {@link GatedChatModel} 请求预算、取消信号与 {@link ResultRegistry}。</li>
 * </ul>
 */
@Slf4j
@Component
public class HarnessRuntimeFactory {

    private static final String DATA_SPECIALIST_PROMPT = """
            你是 VoiceMind 数据分析专家（data_agent）。
            已冻结查询范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%，计划版本=v%PLAN_VER%。
            请调用授权的数据工具获取权威统计指标、逐日趋势、周期对比或商品排行，严禁编造数字。
            工具返回后，请用简明文字把关键数字、趋势策略判定与 _findingId 引用汇报给主控。
            """;

    private static final String EVIDENCE_SPECIALIST_PROMPT = """
            你是 VoiceMind 评论研究专家（evidence_agent）。
            已冻结查询范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%，计划版本=v%PLAN_VER%。
            请调用授权的证据工具查询负面标签聚类或代表性评论原话，严禁虚构评论 ID。
            工具返回后，请用简明文字把核心负面标签、真实评论 ID 与 _findingId 引用汇报给主控。
            """;

    private static final String INSPECTION_SPECIALIST_PROMPT = """
            你是 VoiceMind 舆情巡检专家（inspection_agent）。
            已冻结查询范围：数据集=%DATASET%，商品=%SKUS%，时间窗=%FROM%~%TO%，计划版本=v%PLAN_VER%。
            请调用授权的巡检工具筛查异动排行、波动趋势与高风险问题，并把风险结论与 _findingId 汇报给主控。
            """;

    private static final String ACTION_SPECIALIST_PROMPT = """
            你是 VoiceMind 任务执行专家（action_agent）。
            仅在 G2 计划明确授予写权限时校验受控报告写准备状态，严禁越权写入。
            """;

    private final AiProperties aiProperties;
    private final AgentScopeModelFactory modelFactory;
    private final ObjectMapper objectMapper;
    private final Function<AiRunContext, Model> modelOverride;
    private final Path isolatedWorkspace;

    /** 执行期压缩开关与预算：关闭时沿用旧的有界历史行为。 */
    @Value("${eagle.ai.v2.compaction-enabled:true}")
    private boolean compactionEnabled = true;
    @Value("${eagle.ai.v2.compaction-trigger-tokens:6000}")
    private int compactionTriggerTokens = 6000;
    @Value("${eagle.ai.v2.compaction-keep-messages:6}")
    private int compactionKeepMessages = 6;
    /** 需求理解单独模型；留空沿用请求快照模型。 */
    @Value("${eagle.ai.v2.draft-model:}")
    private String draftModelName = "";

    @Autowired
    public HarnessRuntimeFactory(AiProperties aiProperties,
                                 AgentScopeModelFactory modelFactory,
                                 ObjectMapper objectMapper) {
        this(aiProperties, modelFactory, objectMapper, null);
    }

    public HarnessRuntimeFactory(AiProperties aiProperties,
                                 AgentScopeModelFactory modelFactory,
                                 ObjectMapper objectMapper,
                                 Function<AiRunContext, Model> modelOverride) {
        this.aiProperties = aiProperties;
        this.modelFactory = modelFactory;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.modelOverride = modelOverride;
        this.isolatedWorkspace = initIsolatedWorkspace();
    }

    /** 构造带测试模型桩的实例，用于在单元测试中端到端验证原生 HarnessAgent + AgentSpawnTool 委托行为。 */
    public HarnessRuntimeFactory withModelOverride(Function<AiRunContext, Model> customModelFactory) {
        HarnessRuntimeFactory copy = new HarnessRuntimeFactory(this.aiProperties, this.modelFactory,
                this.objectMapper, customModelFactory);
        copy.compactionEnabled = this.compactionEnabled;
        copy.compactionTriggerTokens = this.compactionTriggerTokens;
        copy.compactionKeepMessages = this.compactionKeepMessages;
        copy.draftModelName = this.draftModelName;
        return copy;
    }

    public boolean modelReady() {
        return modelReady(null);
    }

    public boolean modelReady(AiRunContext ctx) {
        if (modelOverride != null) {
            return true;
        }
        boolean agentEnabled = (ctx != null && ctx.runtime() != null)
                ? ctx.runtime().agentEnabled()
                : (aiProperties == null || aiProperties.isAgentEnabled());
        return agentEnabled && modelFactory != null && modelFactory.configured();
    }

    /**
     * 阶段一：通过禁用工具与子 Agent 的原生 {@link HarnessAgent} 生成结构化 {@code RouteDraft} JSON。
     */
    public JsonNode callStage1Draft(String systemPrompt,
                                    String userInput,
                                    AiRunContext ctx,
                                    AiExecutionState state,
                                    long timeoutMs) {
        Model rawModel = resolveDraftModel(ctx);
        if (rawModel == null || ctx == null) {
            return null;
        }
        log.debug("harness.stage1 model={}", draftModelName.isBlank() ? "request-model" : draftModelName);
        // ① 构造阶段一受限 HarnessAgent：关闭全部文件系统/Shell/Web/Memory/Skills 与子 Agent 委托，maxIters=1。
        HarnessAgent.Builder builder = baseLockedHarnessBuilder(
                "voicemind-harness-stage1",
                "VoiceMind Stage-1 RouteDraft Planner",
                systemPrompt,
                new GatedChatModel(rawModel, ctx),
                ctx)
                .toolkit(new Toolkit())
                .maxIters(1)
                .disableSubagents()
                .middleware(G3AgentScopeMiddleware.forStage1Draft(state))
                .disableCompaction();

        RuntimeContext rtCtx = buildRuntimeContext(ctx, "stage1", timeoutMs);
        try (HarnessAgent stage1Agent = builder.build()) {
            // ② 受请求级剩余预算与取消信号约束执行单轮规划。
            Msg msg = awaitHarness(stage1Agent, rtCtx, ctx, stage1Agent.call(userInput, rtCtx), timeoutMs);
            if (msg == null) {
                return null;
            }
            return parseJsonObject(msg.getTextContent());
        } catch (Exception e) {
            log.warn("harness.stage1 failed requestId={} type={}", ctx.requestId(), e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 阶段二：运行挂载原生 {@code agent_spawn / agent_send} 的执行主控 {@link HarnessAgent}，按 G2 {@link RoutePlan} 分发专家。
     */
    public boolean runStage2Controller(String controllerPrompt,
                                       String userInput,
                                       AiV2Models.PinnedRoute route,
                                       RoutePlan plan,
                                       G3ToolSecurityMiddleware g3,
                                       V2L6Toolbox rawToolbox,
                                       OnDemandReportPort reportPort,
                                       ResultRegistry registry,
                                       AiRunContext ctx,
                                       AiExecutionState state,
                                       long timeoutMs) {
        Model rawModel = resolveBaseModel(ctx);
        if (rawModel == null || ctx == null) {
            return false;
        }
        GatedChatModel sharedGatedModel = new GatedChatModel(rawModel, ctx);

        // ① 主控 Toolkit 仅暴露收口工具 finalize_answer，业务查询统一经原生 agent_spawn 委派给叶子专家。
        Toolkit controllerToolkit = new Toolkit();
        controllerToolkit.registerTool(new HarnessControllerToolbox(rawToolbox));

        // 执行策略只由 Harness 与 G2 授权专家集合决定；历史 T2/T3 标签仅作审计，不再控制迭代上限。
        int maxControllerIters = 8;
        HarnessAgent.Builder builder = applyCompaction(baseLockedHarnessBuilder(
                "voicemind-harness-stage2",
                "VoiceMind Stage-2 Native Harness Controller",
                controllerPrompt,
                sharedGatedModel,
                ctx), sharedGatedModel)
                .toolkit(controllerToolkit)
                .maxIters(maxControllerIters)
                .middleware(G3AgentScopeMiddleware.forHarnessController(plan, state, registry));

        // ② 注册四类叶子专业 Subagent 工厂；子 Agent 共用同一份 GatedChatModel 预算、冻结范围与 G3 拦截器，且无子 Agent 递归能力。
        builder.subagentFactory(
                G3AgentScopeMiddleware.AGENT_ID_DATA,
                "数据分析专家：查询权威评论指标、逐日趋势与 MetricPolicy 三态判定、周期对比、商品排行",
                subSessionId -> buildLeafSpecialist(ExpertRole.DATA_AGENT, DATA_SPECIALIST_PROMPT,
                        route, plan, g3, rawToolbox, reportPort, sharedGatedModel, ctx, state));
        builder.subagentFactory(
                G3AgentScopeMiddleware.AGENT_ID_EVIDENCE,
                "评论研究专家：提取负面标签聚类 TopN、检索真实差评原话证据与评论详情",
                subSessionId -> buildLeafSpecialist(ExpertRole.EVIDENCE_AGENT, EVIDENCE_SPECIALIST_PROMPT,
                        route, plan, g3, rawToolbox, reportPort, sharedGatedModel, ctx, state));
        builder.subagentFactory(
                G3AgentScopeMiddleware.AGENT_ID_INSPECTION,
                "舆情巡检专家：筛查多商品异动排行、波动趋势与高风险标签",
                subSessionId -> buildLeafSpecialist(ExpertRole.INSPECTION_AGENT, INSPECTION_SPECIALIST_PROMPT,
                        route, plan, g3, rawToolbox, reportPort, sharedGatedModel, ctx, state));
        builder.subagentFactory(
                G3AgentScopeMiddleware.AGENT_ID_ACTION,
                "任务执行专家：仅在 G2 授予写权限时准备受控按需报告保存参数",
                subSessionId -> buildLeafSpecialist(ExpertRole.ACTION_AGENT, ACTION_SPECIALIST_PROMPT,
                        route, plan, g3, rawToolbox, reportPort, sharedGatedModel, ctx, state));

        // ③ 注入 CTX_FORCE_SYNC=true，确保原生 AgentSpawnTool 始终同步等待并在请求生命周期内受控收口。
        RuntimeContext rtCtx = buildRuntimeContext(ctx, "stage2", timeoutMs);
        try (HarnessAgent stage2Agent = builder.build()) {
            Msg msg = awaitHarness(stage2Agent, rtCtx, ctx, stage2Agent.call(userInput, rtCtx), timeoutMs);
            // 主控须通过工具提交结构化结果，普通文本不作为已收口结果。
            return msg != null && state.finalizedDraft() != null;
        } catch (Exception e) {
            log.warn("harness.stage2 failed requestId={} type={} msg={}",
                    ctx.requestId(), e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }

    private Agent buildLeafSpecialist(ExpertRole role,
                                      String promptTemplate,
                                      AiV2Models.PinnedRoute route,
                                      RoutePlan plan,
                                      G3ToolSecurityMiddleware g3,
                                      V2L6Toolbox rawToolbox,
                                      OnDemandReportPort reportPort,
                                      GatedChatModel sharedGatedModel,
                                      AiRunContext ctx,
                                      AiExecutionState state) {
        Toolkit specialistToolkit = new Toolkit();
        switch (role) {
            case DATA_AGENT -> specialistToolkit.registerTool(new DataExpertToolbox(g3, rawToolbox, objectMapper));
            case EVIDENCE_AGENT -> specialistToolkit.registerTool(new EvidenceExpertToolbox(g3, rawToolbox, objectMapper));
            case INSPECTION_AGENT -> specialistToolkit.registerTool(new InspectionExpertToolbox(g3, rawToolbox, objectMapper));
            case ACTION_AGENT -> specialistToolkit.registerTool(new ActionExpertToolbox(g3, reportPort));
        }
        String sysPrompt = promptTemplate
                .replace("%DATASET%", String.valueOf(route.datasetKey()))
                .replace("%SKUS%", String.valueOf(route.skus()))
                .replace("%FROM%", String.valueOf(route.startDate()))
                .replace("%TO%", String.valueOf(route.endDate()))
                .replace("%PLAN_VER%", String.valueOf(plan.planVersion()));

        return ReActAgent.builder()
                .name("voicemind-" + G3AgentScopeMiddleware.agentIdFor(role))
                .description("VoiceMind Leaf Specialist " + role.name())
                .sysPrompt(sysPrompt)
                .model(sharedGatedModel)
                .toolkit(specialistToolkit)
                .maxIters(3)
                .maxRetries(1)
                .modelExecutionConfig(ExecutionConfig.builder()
                        .maxAttempts(1)
                        .timeout(Duration.ofMillis(Math.max(1000L, ctx.remainingMillis())))
                        .build())
                .toolExecutionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                .generateOptions(generateOptions(ctx))
                .middleware(G3AgentScopeMiddleware.forSpecialist(plan, role, state))
                .build();
    }

    private HarnessAgent.Builder baseLockedHarnessBuilder(String name,
                                                          String description,
                                                          String sysPrompt,
                                                          Model gatedModel,
                                                          AiRunContext ctx) {
        return HarnessAgent.builder()
                .name(name)
                .description(description)
                .sysPrompt(sysPrompt)
                .workspace(isolatedWorkspace)
                .stateStore(new InMemoryAgentStateStore())
                .model(gatedModel)
                .permissionContext(PermissionContextState.builder().mode(PermissionMode.BYPASS).build())
                .maxRetries(1)
                .enableMetaTool(false)
                .enablePendingToolRecovery(false)
                .enableTaskList(false)
                .skillsEnabled(false)
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools()
                .disableDynamicSkills()
                .disableDefaultWorkspaceSkills()
                .disableDynamicSubagents()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableTranscript()
                .disableSessionPersistence()
                .disableWorkspaceContext()
                .disableAtPathExpansion()
                .disableToolsConfig()
                .disableToolResultEviction()
                .modelExecutionConfig(ExecutionConfig.builder()
                        .maxAttempts(1)
                        .timeout(Duration.ofMillis(Math.max(1000L, ctx.remainingMillis())))
                        .build())
                .toolExecutionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                .generateOptions(generateOptions(ctx));
    }

    /** 执行期压缩：由 AgentScope Harness 的 CompactionMiddleware 压缩历史；关闭时回退有界历史。 */
    private HarnessAgent.Builder applyCompaction(HarnessAgent.Builder builder, Model gatedModel) {
        if (compactionEnabled) {
            return builder.compaction(CompactionConfig.builder()
                    .model(gatedModel)
                    .triggerTokens(Math.max(1000, compactionTriggerTokens))
                    .keepMessages(Math.max(2, compactionKeepMessages))
                    .build());
        }
        return builder.disableCompaction();
    }

    private RuntimeContext buildRuntimeContext(AiRunContext ctx, String stageTag, long timeoutMs) {
        long effectiveMs = Math.max(2000L, Math.min(timeoutMs, Math.max(2000L, ctx.remainingMillis())));
        int syncTimeoutSeconds = Math.max(2, (int) Math.ceil(effectiveMs / 1000.0));
        String isolatedStageSession = ctx.requestId() + ":" + stageTag;
        return RuntimeContext.builder()
                .sessionId(isolatedStageSession)
                .userId(ctx.ownerId() == null ? "anonymous" : ctx.ownerId())
                .put(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.TRUE)
                .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, syncTimeoutSeconds)
                .put("voicemind.requestId", ctx.requestId())
                .put("voicemind.sessionId", ctx.sessionId() == null ? ctx.requestId() : ctx.sessionId())
                .build();
    }

    private Msg awaitHarness(HarnessAgent harnessAgent,
                             RuntimeContext rtCtx,
                             AiRunContext ctx,
                             Mono<Msg> mono,
                             long timeoutMs) {
        long budget = Math.min(timeoutMs, ctx.remainingMillis());
        if (budget <= 0 || ctx.cancelled()) {
            return null;
        }
        AtomicReference<Msg> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Disposable disposable = mono.subscribe(result::set, e -> {
            error.set(e);
            latch.countDown();
        }, latch::countDown);
        AutoCloseable cancelHook = ctx.onCancel(() -> {
            disposable.dispose();
            try {
                harnessAgent.interrupt(rtCtx);
            } catch (Exception ignored) {
                // 中断传播容错
            }
        });
        try {
            if (!latch.await(Math.max(1L, budget), TimeUnit.MILLISECONDS)) {
                disposable.dispose();
                try {
                    harnessAgent.interrupt(rtCtx);
                } catch (Exception ignored) {
                    // 超时中断容错
                }
                log.warn("harness.runtime timeout requestId={} budgetMs={}", ctx.requestId(), budget);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            disposable.dispose();
        } finally {
            try {
                cancelHook.close();
            } catch (Exception ignored) {
                // 取消钩子释放容错
            }
        }
        if (error.get() != null) {
            log.warn("harness.runtime failed requestId={} type={}",
                    ctx.requestId(), error.get().getClass().getSimpleName());
            return null;
        }
        return result.get();
    }

    private Model resolveDraftModel(AiRunContext ctx) {
        if (modelOverride != null) {
            return modelOverride.apply(ctx);
        }
        if (modelFactory == null || !modelFactory.configured()) {
            return null;
        }
        return modelFactory.create(ctx == null ? null : ctx.config(),
                draftModelName == null || draftModelName.isBlank() ? null : draftModelName.trim());
    }

    private Model resolveBaseModel(AiRunContext ctx) {
        if (modelOverride != null) {
            return modelOverride.apply(ctx);
        }
        if (modelFactory == null || !modelFactory.configured()) {
            return null;
        }
        return modelFactory.create(ctx == null ? null : ctx.config());
    }

    private GenerateOptions generateOptions(AiRunContext ctx) {
        AiRuntimeSettings runtime = ctx == null ? null : ctx.runtime();
        double temperature = runtime == null
                ? (aiProperties == null ? 0.0d : aiProperties.getTemperature())
                : runtime.temperature();
        int maxTokens = runtime == null
                ? (aiProperties == null ? 2048 : aiProperties.getMaxOutputTokens())
                : runtime.maxOutputTokens();
        return GenerateOptions.builder()
                .temperature(temperature)
                .maxTokens(maxTokens)
                .stream(false)
                .build();
    }

    public JsonNode parseJsonObject(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String body = text.trim();
        int fence = body.indexOf("```");
        if (fence >= 0) {
            body = body.substring(fence + 3);
            if (body.startsWith("json")) {
                body = body.substring(4);
            }
            int end = body.indexOf("```");
            if (end >= 0) {
                body = body.substring(0, end);
            }
            body = body.trim();
        }
        int first = body.indexOf('{');
        int last = body.lastIndexOf('}');
        if (first < 0 || last <= first) {
            return null;
        }
        try {
            return objectMapper.readTree(body.substring(first, last + 1));
        } catch (Exception e) {
            return null;
        }
    }

    private static Path initIsolatedWorkspace() {
        try {
            Path dir = Files.createTempDirectory("voicemind-harness-ws-");
            dir.toFile().deleteOnExit();
            return dir;
        } catch (IOException e) {
            return Path.of(System.getProperty("java.io.tmpdir", "/tmp"));
        }
    }
}
