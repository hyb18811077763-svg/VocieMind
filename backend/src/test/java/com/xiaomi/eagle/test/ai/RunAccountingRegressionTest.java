package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AiAgentRun;
import com.xiaomi.eagle.repository.AiAgentRunRepository;
import com.xiaomi.eagle.repository.AiConversationMessageRepository;
import com.xiaomi.eagle.repository.AiConversationRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行记录回归：真实计数落库、取消/成功竞态只写一次终态、取消后不写成功消息。
 *
 * <p>对应修复书 D8 与 F3 的终态原子性：终态只能由条件更新抢占，
 * 不允许「读到 RUNNING 就覆盖」这种做法。
 */
class RunAccountingRegressionTest {

    private AiConversationRepository conversationRepository;
    private AiConversationMessageRepository messageRepository;
    private AiAgentRunRepository runRepository;
    private AiConversationService service;

    @BeforeEach
    void setUp() {
        conversationRepository = mock(AiConversationRepository.class);
        messageRepository = mock(AiConversationMessageRepository.class);
        runRepository = mock(AiAgentRunRepository.class);
        BeautyDemoDatasetService datasetService = mock(BeautyDemoDatasetService.class);
        ViewModels.DatasetView dataset = mock(ViewModels.DatasetView.class);
        when(dataset.getDatasetVersion()).thenReturn("dataset-v1");
        when(datasetService.current()).thenReturn(dataset);
        service = new AiConversationService(conversationRepository, messageRepository, runRepository,
                datasetService, mock(com.xiaomi.eagle.repository.CommentRepository.class),
                new AiProperties(), new ObjectMapper(),
                new com.xiaomi.eagle.ai.routing.RouterPromptProvider());
    }

    @Test
    void finishWritesRealCountersAndUsage() {
        when(runRepository.finishIfRunning(eq("owner"), eq("req-1"), eq("SUCCEEDED"), any(), any(),
                anyString(), eq("agentscope"), eq(1), eq(2), anyString(), any(), eq(null), eq(11), eq(7)))
                .thenReturn(1);

        boolean ok = service.finishRun("owner", "req-1", "SUCCEEDED", Map.of("answer", "x"),
                Map.of("provider", "agentscope", "modelCalls", 1, "toolCalls", 2,
                        "toolTrace", List.of(Map.of("name", "get_overview")),
                        "inputTokens", 11, "outputTokens", 7), null);
        assertTrue(ok);
    }

    @Test
    void successfulCompletionIsSkippedWhenRunAlreadyCancelled() {
        when(runRepository.finishIfRunning(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        boolean saved = service.completeSuccess("owner", "c1", "req-1",
                Map.of("answer", "x"), "答案", Map.of("provider", "agentscope"), null);
        assertFalse(saved, "终态已被取消抢占时不得再写成功");
        verify(messageRepository, never()).save(any());
    }

    @Test
    void successfulCompletionPersistsAnswerAndAssistantMessage() {
        when(runRepository.finishIfRunning(anyString(), anyString(), eq("SUCCEEDED"), any(), any(), any(),
                eq("agentscope"), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(messageRepository.findFirstByConversationIdAndRequestIdAndRole("c1", "req-1", "ASSISTANT"))
                .thenReturn(Optional.empty());
        when(conversationRepository.findById("c1")).thenReturn(Optional.empty());

        boolean saved = service.completeSuccess("owner", "c1", "req-1",
                Map.of("answer", "x"), "答案", Map.of("provider", "agentscope"), null);
        assertTrue(saved);
        ArgumentCaptor<com.xiaomi.eagle.entity.AiConversationMessage> captor =
                ArgumentCaptor.forClass(com.xiaomi.eagle.entity.AiConversationMessage.class);
        verify(messageRepository).save(captor.capture());
        assertEquals("ASSISTANT", captor.getValue().getRole());
        assertTrue(captor.getValue().getContentJson().contains("答案"));
    }

    @Test
    void runDetailCarriesToolTraceAndCounters() {
        AiAgentRun run = new AiAgentRun();
        run.setId("run-1");
        run.setRequestId("req-1");
        run.setConversationId("c1");
        run.setState("SUCCEEDED");
        run.setProvider("agentscope");
        run.setModelCalls(1);
        run.setToolCalls(2);
        run.setInputTokens(11);
        run.setOutputTokens(7);
        run.setAnswerJson("{\"answer\":\"x\"}");
        run.setToolTraceJson("[{\"name\":\"get_overview\"},{\"name\":\"get_trend\"}]");

        var detail = service.detail(run);
        assertEquals(2, detail.tools().size());
        assertEquals("get_trend", detail.tools().get(1));
        assertEquals(11, detail.inputTokens());
    }

    @Test
    void statsCountUsageMissingInsteadOfFakeZero() {
        AiAgentRun withUsage = new AiAgentRun();
        withUsage.setState("SUCCEEDED");
        withUsage.setProvider("agentscope");
        withUsage.setElapsedMs(900L);
        withUsage.setInputTokens(10);
        withUsage.setOutputTokens(5);
        AiAgentRun missing = new AiAgentRun();
        missing.setState("SUCCEEDED");
        missing.setProvider("agentscope");
        missing.setElapsedMs(1100L);
        when(runRepository.findByOwnerHashAndStartedAtAfterOrderByStartedAtDescIdDesc(eq("owner"), any()))
                .thenReturn(List.of(withUsage, missing));

        var stats = service.stats("owner", 7);
        assertEquals(1, stats.usageMissing());
        assertEquals(10, stats.inputTokens());
        assertEquals(1100L, stats.p95ElapsedMs(), "P95 按 nearest-rank 取最大项");
    }
}
