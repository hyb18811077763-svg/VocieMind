package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.context.AiContextAssembler;
import com.xiaomi.eagle.ai.context.AiConversationSummaryEntity;
import com.xiaomi.eagle.ai.context.AiConversationSummaryRepository;
import com.xiaomi.eagle.entity.AiConversationMessage;
import com.xiaomi.eagle.repository.AiConversationMessageRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 上下文：滚动摘要版本推进、近期原文预算裁剪、摘要与当前请求同时进入提示词。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_context_summary;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false",
        "voicemind.ai.redis.enabled=false"
})
@Transactional
class ContextSummaryTest {

    @Autowired
    private AiContextAssembler assembler;

    @Autowired
    private AiConversationSummaryRepository summaryRepository;

    @Autowired
    private AiConversationMessageRepository messageRepository;

    @Test
    void summaryAdvancesByVersionAndContextKeepsBoundaries() {
        String conversationId = UUID.randomUUID().toString();
        for (int i = 0; i < 14; i++) {
            AiConversationMessage message = new AiConversationMessage();
            message.setId(UUID.randomUUID().toString());
            message.setConversationId(conversationId);
            message.setRequestId("req-" + i);
            message.setRole(i % 2 == 0 ? "USER" : "ASSISTANT");
            message.setContentJson("{\"text\":\"" + (i % 2 == 0 ? "第" + i + "个问题：差评为什么上涨"
                    : "第" + i + "个回答：物流时效与包装破损是主要原因") + "\"}");
            message.setCreatedAt(Instant.now().plusSeconds(i));
            messageRepository.save(message);
        }

        assembler.refreshSummary(conversationId);
        AiConversationSummaryEntity first = summaryRepository.findById(conversationId).orElse(null);
        assertNotNull(first);
        assertEquals(1L, first.getSummaryVersion());
        assertTrue(first.getSummaryText().contains("物流") || first.getSummaryText().contains("差评"));
        assertNotNull(first.getCoveredMessageId());

        String context = assembler.assemble(conversationId, "那本周呢？", "缺少日期范围",
                "dataset=ds:美妆:demo, skus=7001", 4000);
        assertTrue(context.contains("[历史摘要 v1]"));
        assertTrue(context.contains("[最近原文]"));
        assertTrue(context.contains("[当前请求] 那本周呢？"));
        assertTrue(context.contains("[待补字段] 缺少日期范围"));
        assertTrue(context.contains("[授权边界] dataset=ds:美妆:demo, skus=7001"));
        // 预算裁剪：上下文不超过配置与固定区给的上限太多。
        assertTrue(context.length() <= 6000, "context too long: " + context.length());

        assembler.refreshSummary(conversationId);
        AiConversationSummaryEntity second = summaryRepository.findById(conversationId).orElseThrow();
        assertTrue(second.getSummaryVersion() >= 2, "摘要必须按版本条件推进");
    }

    @Test
    void versionConditionalUpdateRejectsStaleWriter() {
        String conversationId = UUID.randomUUID().toString();
        AiConversationSummaryEntity entity = new AiConversationSummaryEntity();
        entity.setConversationId(conversationId);
        entity.setCoveredMessageId("m1");
        entity.setSummaryText("old");
        entity.setSummaryVersion(3L);
        entity.setReviewedMessages(2);
        entity.setUpdatedAt(Instant.now());
        summaryRepository.saveAndFlush(entity);

        int stale = summaryRepository.updateIfVersion(conversationId, 2L, 3L, "m2", "stale", 3, Instant.now());
        assertEquals(0, stale, "旧版本写入必须失败");
        int fresh = summaryRepository.updateIfVersion(conversationId, 3L, 4L, "m2", "fresh", 3, Instant.now());
        assertEquals(1, fresh);
        assertEquals(4L, summaryRepository.findById(conversationId).orElseThrow().getSummaryVersion());
    }
}
