package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.config.NacosAiProperties;
import com.xiaomi.eagle.platform.ai.AgentAskRequest;
import com.xiaomi.eagle.platform.ai.AgentAskResponse;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import com.xiaomi.eagle.platform.ai.AiAgentPort;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.PlatformAiFacade;
import com.xiaomi.eagle.platform.ai.RuleAiAnalyzer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行参数热更新的真实效果：provider=rule 不再打模型、agentEnabled=false 只关工具问答、
 * 次数/历史上限按新版本生效，越界配置整份拒绝且不生效。
 */
class RuntimeRefreshTest {

    private AiConfigManager manager(AiProperties props) {
        return new AiConfigManager(props, new NacosAiProperties(), AiConfigManager.loadLocalPrompts());
    }

    @Test
    void providerRuleDisablesModelButKeepsRuleAnalysis() {
        AiProperties props = new AiProperties();
        AiConfigManager manager = manager(props);
        manager.applyRuntime(runtime("runtime-rule", "rule", true, 1, 3));

        AgentScopeAiAnalyzer agentAnalyzer = mock(AgentScopeAiAnalyzer.class);
        RuleAiAnalyzer ruleAnalyzer = mock(RuleAiAnalyzer.class);
        AnalyzeResponse ruleResponse = AnalyzeResponse.builder().provider("rule").status("OK").build();
        when(ruleAnalyzer.analyze(any(AnalyzeRequest.class), any())).thenReturn(ruleResponse);

        AiRunCoordinator coordinator = new AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4, manager);
        PlatformAiFacade facade = new PlatformAiFacade(props, agentAnalyzer, ruleAnalyzer,
                mock(AiAgentPort.class), coordinator, manager);

        AiRunContext ctx = coordinator.newContext("r1", "owner", null, System.currentTimeMillis(), null);
        assertEquals("rule", ctx.runtime().provider());
        assertEquals(1, ctx.maxModelCalls(), "次数上限取快照值");
        assertEquals(3, ctx.runtime().historyTurns(), "历史轮数取快照值");

        facade.analyze(new AnalyzeRequest(), ctx);
        verify(ruleAnalyzer).analyze(any(AnalyzeRequest.class), any());
        verify(agentAnalyzer, never()).analyze(any(AnalyzeRequest.class), any());

        // provider=rule 时，即使 agentEnabled=true，工具问答也必须关闭
        AgentAskResponse ask = facade.agentAsk(new AgentAskRequest(), ctx);
        assertEquals("UNAVAILABLE", ask.getStatus());
        assertFalse(facade.agentEnabled(ctx));
    }

    @Test
    void agentDisabledOnlyClosesToolQa() {
        AiProperties props = new AiProperties();
        AiConfigManager manager = manager(props);
        manager.applyRuntime(runtime("runtime-no-agent", "agentscope", false, 4, 10));

        AgentScopeAiAnalyzer agentAnalyzer = mock(AgentScopeAiAnalyzer.class);
        RuleAiAnalyzer ruleAnalyzer = mock(RuleAiAnalyzer.class);
        AiAgentPort port = mock(AiAgentPort.class);
        AiRunCoordinator coordinator = new AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4, manager);
        PlatformAiFacade facade = new PlatformAiFacade(props, agentAnalyzer, ruleAnalyzer, port,
                coordinator, manager);

        AiRunContext ctx = coordinator.newContext("r2", "owner", null, System.currentTimeMillis(), null);
        assertFalse(facade.agentEnabled(ctx));
        facade.agentAsk(new AgentAskRequest(), ctx);
        verify(port, never()).ask(any(), any());

        when(agentAnalyzer.analyze(any(AnalyzeRequest.class), any())).thenReturn(
                AnalyzeResponse.builder().provider("agentscope").status("OK").build());
        facade.analyze(new AnalyzeRequest(), ctx);
        verify(agentAnalyzer).analyze(any(AnalyzeRequest.class), any());
    }

    @Test
    void outOfRangeRuntimeIsRejectedAndDoesNotApply() {
        AiProperties props = new AiProperties();
        AiConfigManager manager = manager(props);
        manager.applyRuntime(runtime("runtime-ok", "agentscope", true, 4, 10));
        String before = manager.current().effectiveConfigVersion();

        AiConfigManager.ApplyResult bad = manager.applyRuntime(
                runtime("runtime-bad", "agentscope", true, 99, 10));
        assertFalse(bad.applied());
        assertEquals("OUT_OF_RANGE", bad.reason());
        assertEquals(before, manager.current().effectiveConfigVersion());

        AiRunCoordinator coordinator = new AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4, manager);
        AiRunContext ctx = coordinator.newContext("r3", "owner", null, System.currentTimeMillis(), null);
        assertEquals(4, ctx.maxModelCalls(), "越界配置不得生效");
    }

    @Test
    void reducedBudgetIsVisibleInContext() {
        AiProperties props = new AiProperties();
        AiConfigManager manager = manager(props);
        manager.applyRuntime(budgetRuntime(2000, 3000));
        AiRunCoordinator coordinator = new AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4, manager);
        AiRunContext ctx = coordinator.newContext("r4", "owner", null, System.currentTimeMillis(), null);
        assertTrue(ctx.modelRemainingMillis() <= 2000);
        assertTrue(ctx.requestRemainingMillis() <= 3000);
        assertTrue(ctx.requestRemainingMillis() > ctx.modelRemainingMillis() - 1);
    }

    private String runtime(String version, String provider, boolean agentEnabled,
                           int maxModelCalls, int historyTurns) {
        return """
                schemaVersion: 1
                version: "%s"
                runtime:
                  provider: %s
                  agentEnabled: %s
                  model: deepseek-chat
                  temperature: 0.2
                  maxOutputTokens: 1024
                  modelBudgetMs: 20000
                  requestTimeoutMs: 25000
                  maxToolCalls: 3
                  maxModelCalls: %d
                  historyTurns: %d
                  historyChars: 20000
                """.formatted(version, provider, agentEnabled, maxModelCalls, historyTurns);
    }

    private String budgetRuntime(long modelBudget, long requestTimeout) {
        return """
                schemaVersion: 1
                version: "runtime-budget"
                runtime:
                  provider: agentscope
                  agentEnabled: true
                  model: deepseek-chat
                  temperature: 0.0
                  maxOutputTokens: 512
                  modelBudgetMs: %d
                  requestTimeoutMs: %d
                  maxToolCalls: 1
                  maxModelCalls: 1
                  historyTurns: 1
                  historyChars: 2000
                """.formatted(modelBudget, requestTimeout);
    }
}
