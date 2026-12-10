package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.conversation.AiConversationModels;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AiAgentRun;
import com.xiaomi.eagle.entity.AiConversation;
import com.xiaomi.eagle.entity.AiConversationMessage;
import com.xiaomi.eagle.repository.AiAgentRunRepository;
import com.xiaomi.eagle.repository.AiConversationMessageRepository;
import com.xiaomi.eagle.repository.AiConversationRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 历史与分页回归：最近 50 条、游标向前翻页、只取成功轮次、版本变化仍可读。
 *
 * <p>对应修复书 D5：升序第 0 页会让长会话只读到最早记录。
 */
class ConversationHistoryRegressionTest {

    private AiConversationRepository conversationRepository;
    private AiConversationMessageRepository messageRepository;
    private AiAgentRunRepository runRepository;
    private BeautyDemoDatasetService datasetService;
    private AiConversationService service;
    private final Instant base = Instant.parse("2026-11-12T01:00:00Z");

    @BeforeEach
    void setUp() {
        conversationRepository = mock(AiConversationRepository.class);
        messageRepository = mock(AiConversationMessageRepository.class);
        runRepository = mock(AiAgentRunRepository.class);
        datasetService = mock(BeautyDemoDatasetService.class);
        ViewModels.DatasetView dataset = mock(ViewModels.DatasetView.class);
        when(dataset.getDatasetVersion()).thenReturn("dataset-v1");
        when(datasetService.current()).thenReturn(dataset);
        AiProperties properties = new AiProperties();
        properties.setHistoryTurns(10);
        properties.setHistoryChars(20000);
        service = new AiConversationService(conversationRepository, messageRepository, runRepository,
                datasetService, mock(com.xiaomi.eagle.repository.CommentRepository.class),
                properties, new ObjectMapper(),
                new com.xiaomi.eagle.ai.routing.RouterPromptProvider());
    }

    private AiConversation conversation(String datasetVersion) {
        AiConversation c = new AiConversation();
        c.setId("c1");
        c.setOwnerHash("owner");
        c.setTitle("会话");
        c.setDatasetVersion(datasetVersion);
        c.setCreatedAt(base);
        c.setUpdatedAt(base);
        return c;
    }

    private AiConversationMessage message(String id, String requestId, String role, String json, long seconds) {
        AiConversationMessage m = new AiConversationMessage();
        m.setId(id);
        m.setConversationId("c1");
        m.setRequestId(requestId);
        m.setRole(role);
        m.setContentJson(json);
        m.setCreatedAt(base.plusSeconds(seconds));
        return m;
    }

    @Test
    void detailReturnsLatestFiftyInAscendingOrder() {
        when(conversationRepository.findByIdAndOwnerHashAndDeletedAtIsNull("c1", "owner"))
                .thenReturn(Optional.of(conversation("dataset-v1")));
        List<AiConversationMessage> desc = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            // 倒序：i=0 是最新一条
            desc.add(message("m" + (50 - i), "r" + (50 - i), "USER",
                    "{\"text\":\"问题" + (50 - i) + "\"}", 1000 - i));
        }
        when(messageRepository.findByConversationIdOrderByCreatedAtDescIdDesc(eq("c1"), any()))
                .thenReturn(desc);

        AiConversationModels.SessionDetail detail = service.detail("owner", "c1");
        assertEquals(50, detail.messages().size());
        assertEquals("m1", detail.messages().get(0).id(), "最旧的在前，便于前端直接渲染");
        assertEquals("m50", detail.messages().get(49).id());
    }

    @Test
    void messagesUseCursorAndReturnAscendingPage() {
        when(conversationRepository.findByIdAndOwnerHashAndDeletedAtIsNull("c1", "owner"))
                .thenReturn(Optional.of(conversation("dataset-v1")));
        AiConversationMessage cursor = message("m10", "r10", "USER", "{\"text\":\"x\"}", 100);
        when(messageRepository.findById("m10")).thenReturn(Optional.of(cursor));
        when(messageRepository.findBeforeCursor(eq("c1"), eq(cursor.getCreatedAt()), eq("m10"), any()))
                .thenReturn(List.of(
                        message("m9", "r9", "USER", "{\"text\":\"9\"}", 90),
                        message("m8", "r8", "ASSISTANT", "{\"text\":\"8\"}", 80)));

        List<AiConversationModels.ChatMessage> page = service.messages("owner", "c1", "m10", 20);
        assertEquals(2, page.size());
        assertEquals("m8", page.get(0).id());
        assertEquals("m9", page.get(1).id());
    }

    @Test
    void cursorFromAnotherConversationIs404() {
        when(conversationRepository.findByIdAndOwnerHashAndDeletedAtIsNull("c1", "owner"))
                .thenReturn(Optional.of(conversation("dataset-v1")));
        AiConversationMessage foreign = message("m10", "r10", "USER", "{\"text\":\"x\"}", 100);
        foreign.setConversationId("other");
        when(messageRepository.findById("m10")).thenReturn(Optional.of(foreign));
        assertThrows(RuntimeException.class, () -> service.messages("owner", "c1", "m10", 20));
    }

    @Test
    void historyKeepsNewestTenSuccessfulTurnsOnly() {
        when(runRepository.findByConversationIdAndStateOrderByStartedAtDescIdDesc(eq("c1"), eq("SUCCEEDED"), any()))
                .thenReturn(runs(12));
        for (int i = 1; i <= 12; i++) {
            when(messageRepository.findByConversationIdAndRequestIdOrderByCreatedAtAsc("c1", "r" + i))
                    .thenReturn(List.of(
                            message("u" + i, "r" + i, "USER", "{\"text\":\"【" + i + "】\"}", i * 2L),
                            message("a" + i, "r" + i, "ASSISTANT", "{\"text\":\"答" + i + "\"}", i * 2L + 1)));
        }
        String history = service.history("c1");
        assertTrue(history.contains("【11】"), "第 11 轮必须保留");
        assertTrue(history.contains("【3】"), "最近 10 轮应包含第 3 轮");
        assertTrue(!history.contains("【1】") && !history.contains("【2】"), "超过 10 轮必须剔除最旧两轮");
        assertTrue(history.indexOf("【3】") < history.indexOf("【11】"), "序列化必须按时间正序");
        assertEquals(10, history.split("\n用户：").length);
    }

    @Test
    void historyDropsWholeOldestTurnsWhenOverCharBudget() {
        AiProperties tight = new AiProperties();
        tight.setHistoryTurns(10);
        tight.setHistoryChars(2000);
        service = new AiConversationService(conversationRepository, messageRepository, runRepository,
                datasetService, mock(com.xiaomi.eagle.repository.CommentRepository.class),
                tight, new ObjectMapper(),
                new com.xiaomi.eagle.ai.routing.RouterPromptProvider());
        when(runRepository.findByConversationIdAndStateOrderByStartedAtDescIdDesc(eq("c1"), eq("SUCCEEDED"), any()))
                .thenReturn(runs(6));
        String big = "很长的回答".repeat(300);
        for (int i = 1; i <= 6; i++) {
            when(messageRepository.findByConversationIdAndRequestIdOrderByCreatedAtAsc("c1", "r" + i))
                    .thenReturn(List.of(
                            message("u" + i, "r" + i, "USER", "{\"text\":\"【" + i + "】\"}", i * 2L),
                            message("a" + i, "r" + i, "ASSISTANT", "{\"text\":\"" + big + "\"}", i * 2L + 1)));
        }
        String history = service.history("c1");
        assertTrue(history.length() <= 2000, "超长历史必须整体丢最旧轮次，不能截半轮");
        assertTrue(history.contains("【6】"));
        assertTrue(!history.contains("【1】"));
    }

    @Test
    void datasetChangeBlocksContinueButKeepsHistoryReadable() {
        when(conversationRepository.findByIdAndOwnerHashAndDeletedAtIsNull("c1", "owner"))
                .thenReturn(Optional.of(conversation("dataset-v0")));
        assertTrue(service.requireReadable("owner", "c1") != null, "版本变化后历史仍可读");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.require("owner", "c1"));
    }

    @Test
    void runPaginationUsesRealTotal() {
        AiAgentRun run = runs(1).get(0);
        when(runRepository.findByOwnerHashOrderByStartedAtDescIdDesc(eq("owner"),
                eq(PageRequest.of(1, 2)))).thenReturn(new PageImpl<>(List.of(run),
                PageRequest.of(1, 2), 57));
        AiConversationModels.PageView<AiConversationModels.RunSummary> page = service.runs("owner", 1, 2);
        assertEquals(1, page.items().size());
        assertEquals(57, page.total(), "total 必须来自数据库 count，而不是本页条数");
    }

    @Test
    void statsIgnoreRunningElapsedAndSeparateRule() {
        List<AiAgentRun> window = new ArrayList<>();
        window.add(run("r1", "SUCCEEDED", "agentscope", 1000L));
        window.add(run("r2", "SUCCEEDED", "rule", 500L));
        window.add(run("r3", "CANCELLED", "agentscope", null));
        window.add(run("r4", "FAILED", "agentscope", null));
        window.add(run("r5", "RUNNING", "agentscope", null));
        when(runRepository.findByOwnerHashAndStartedAtAfterOrderByStartedAtDescIdDesc(eq("owner"), any()))
                .thenReturn(window);
        AiConversationModels.RunStats stats = service.stats("owner", 7);
        assertEquals(5, stats.total());
        assertEquals(2, stats.aiSucceeded());
        assertEquals(1, stats.ruleFallback());
        assertEquals(1, stats.failed());
        assertEquals(1, stats.cancelled());
        assertEquals(750d, stats.avgElapsedMs(), 0.01);
        assertEquals(1000L, stats.p95ElapsedMs(), "P95 只用成功且有耗时的记录");
    }

    private List<AiAgentRun> runs(int count) {
        List<AiAgentRun> list = new ArrayList<>();
        for (int i = count; i >= 1; i--) {
            list.add(run("r" + i, "SUCCEEDED", "agentscope", 100L));
        }
        return list;
    }

    private AiAgentRun run(String requestId, String state, String provider, Long elapsed) {
        AiAgentRun run = new AiAgentRun();
        run.setId("id-" + requestId);
        run.setOwnerHash("owner");
        run.setConversationId("c1");
        run.setRequestId(requestId);
        run.setState(state);
        run.setProvider(provider);
        run.setStartedAt(base);
        run.setElapsedMs(elapsed);
        return run;
    }
}
