package com.xiaomi.eagle.platform.ai;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * AI 路由：只有 agentscope 与 rule 两种实现，Python 已从活动工程移除。
 *
 * <p>降级顺序是「AgentScope → 纯 Java 规则」，同一次调用只降级一次；
 * 规则兜底不会再请求模型。状态接口不发模型、不暴露 key 和内部地址。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformAiFacade {

    private final AiProperties properties;
    private final AgentScopeAiAnalyzer agentScopeAnalyzer;
    private final RuleAiAnalyzer ruleAnalyzer;
    private final AiAgentPort aiAgentPort;
    /** 上下文工厂：兼容入口也必须拿到受控预算，而不是在 analyzer 里临时 new。 */
    private final com.xiaomi.eagle.ai.conversation.AiRunCoordinator runCoordinator;
    private final AiConfigManager configManager;

    public AnalyzeResponse analyze(AnalyzeRequest request) {
        return analyze(request, null);
    }

    /** 带预算/取消上下文的分析；报告、预置问答、研判都从这里进。 */
    public AnalyzeResponse analyze(AnalyzeRequest request, AiRunContext context) {
        AiRunContext ctx = context != null ? context : runCoordinator.newContext(
                "analyze-" + System.nanoTime(), "system", null, System.currentTimeMillis(), null);
        if (!"agentscope".equals(providerName(ctx))) {
            return ruleAnalyzer.analyze(request, ctx);
        }
        try {
            AnalyzeResponse response = agentScopeAnalyzer.analyze(request, ctx);
            if (response != null && "OK".equalsIgnoreCase(response.getStatus())) {
                return response;
            }
            String reason = response == null ? "空响应" : response.getStatus() + " " + response.getError();
            log.info("ai.fallback analyze reason={}", reason);
            // 规则分支是纯 Java 模板，不会二次请求模型；一次 HTTP 只发生一轮付费调用。
            AnalyzeResponse rule = ruleAnalyzer.analyze(request, ctx);
            if (rule != null && StringUtils.hasText(reason)) {
                rule.setError(reason);
            }
            return rule;
        } catch (RuntimeException e) {
            log.warn("ai.analyze error={}", e.getMessage());
            return ruleAnalyzer.analyze(request, ctx);
        }
    }

    /**
     * agent 入口：provider=agentscope 且开关打开才打模型。
     * 其它情况返回 UNAVAILABLE，由调用方回退现有规则问答，绝不假装工具调用成功。
     */
    public AgentAskResponse agentAsk(AgentAskRequest request, AiRunContext context) {
        if (!agentEnabled(context)) {
            AgentAskResponse off = new AgentAskResponse();
            off.setProvider("agentscope");
            off.setStatus("UNAVAILABLE");
            off.setError("agent 未开启或 provider=rule");
            return off;
        }
        AiRunContext ctx = context != null ? context : runCoordinator.newContext(
                "ask-" + System.nanoTime(), "system", null, System.currentTimeMillis(), null);
        return aiAgentPort.ask(request, ctx);
    }

    /**
     * 带路由计划的分析入口：计划来自 Java 校验，分析 Agent 不得改范围。
     * 模型关闭时仍返回 UNAVAILABLE，由调用方按既有规则路径处理，不在这里偷偷放宽。
     */
    public AgentAskResponse agentAsk(AgentAskRequest request, AiRunContext context,
                                     com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan plan) {
        if (!agentEnabled(context) && context == null) {
            AgentAskResponse off = new AgentAskResponse();
            off.setProvider("agentscope");
            off.setStatus("UNAVAILABLE");
            off.setError("agent 未开启或 provider=rule");
            return off;
        }
        AiRunContext ctx = context != null ? context : runCoordinator.newContext(
                "ask-" + System.nanoTime(), "system", null, System.currentTimeMillis(), null);
        return agentScopeAnalyzer.ask(request, ctx, plan);
    }

    public AgentAskResponse agentAsk(AgentAskRequest request) {
        return agentAsk(request, null);
    }

    public boolean agentEnabled() {
        return agentEnabled(null);
    }

    /** 请求内以快照为准：同一次请求里 provider/agent 开关不能上下游不同源。 */
    public boolean agentEnabled(AiRunContext context) {
        AiRuntimeSettings runtime = context == null ? null : context.runtime();
        if (runtime != null) {
            return runtime.agentEnabled() && "agentscope".equals(runtime.provider());
        }
        return properties.isAgentEnabled() && "agentscope".equals(currentName());
    }

    public boolean modelConfigured() {
        return "agentscope".equals(currentName()) && agentScopeAnalyzer.ready();
    }

    /** 请求级 provider：有快照用快照，运行状态查询才回读当前配置。 */
    private String providerName(AiRunContext context) {
        AiRuntimeSettings runtime = context == null ? null : context.runtime();
        return runtime == null ? currentName() : runtime.provider();
    }

    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("provider", currentName());
        map.put("modelConfigured", agentScopeAnalyzer.ready());
        map.put("agentEnabled", agentEnabled());
        map.put("model", properties.getModel());
        map.put("baseUrlConfigured", StringUtils.hasText(properties.getBaseUrl()));
        map.put("endpointPath", properties.getEndpointPath());
        map.put("modelBudgetMs", properties.getModelBudgetMs());
        map.put("requestTimeoutMs", properties.getRequestTimeoutMs());
        map.put("maxToolCalls", properties.getMaxToolCalls());
        map.put("concurrency", properties.getConcurrency());
        map.put("queueCapacity", properties.getQueueCapacity());
        map.put("demoMonitorEnabled", properties.isDemoMonitorEnabled());
        map.put("note", "provider=agentscope 时模型在 JVM 内调用；未配 key 自动走 rule，不再依赖 Python/8100");
        AiConfigSnapshot snapshot = configManager == null ? null : configManager.current();
        if (snapshot != null) {
            // 展示当前生效值（可能来自 Nacos），并附带可追溯的版本/哈希/来源，不含正文与凭据。
            map.put("model", snapshot.runtimeSettings().model());
            map.put("modelBudgetMs", snapshot.runtimeSettings().modelBudgetMs());
            map.put("requestTimeoutMs", snapshot.runtimeSettings().requestTimeoutMs());
            map.put("maxToolCalls", snapshot.runtimeSettings().maxToolCalls());
            map.put("temperature", snapshot.runtimeSettings().temperature());
            map.put("maxOutputTokens", snapshot.runtimeSettings().maxOutputTokens());
            map.put("config", configManager.status());
        }
        return map;
    }

    public AiAnalyzerPort current() {
        return "agentscope".equals(currentName()) ? agentScopeAnalyzer : ruleAnalyzer;
    }

    private String currentName() {
        String raw = properties == null ? null : properties.getProvider();
        if (!StringUtils.hasText(raw)) {
            return "rule";
        }
        String p = raw.trim().toLowerCase(Locale.ROOT);
        return "agentscope".equals(p) ? "agentscope" : "rule";
    }
}
