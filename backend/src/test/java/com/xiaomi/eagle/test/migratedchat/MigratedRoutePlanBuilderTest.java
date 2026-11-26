package com.xiaomi.eagle.test.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Intent;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.PendingDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RouteDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedRoutePlanBuilder;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补参合并：这是「先问一句再答」的核心规则，错了会拿上一轮的商品回答这一轮的问题。
 *
 * <p>只测纯合并逻辑（不碰数据库），因为合并规则本身就是风险点：
 * 新问题绝不能继承旧槽位，补参必须只补缺失项。
 */
class MigratedRoutePlanBuilderTest {

    private final MigratedRoutePlanBuilder builder = new MigratedRoutePlanBuilder(
            null, null, null, null, null, null);

    private PendingDraft pending() {
        RouteDraft draft = new RouteDraft(Intent.NEW_QUESTION, Template.COMPARISON,
                Map.of("days", 7), List.of("product"), "要看哪个商品？", 0.8d);
        return new PendingDraft("最近7天差评率比前7天高吗", draft, 1, "ds-1", "v1",
                System.currentTimeMillis(), PendingDraft.KIND);
    }

    @Test
    void mergesClarificationAnswerIntoPendingSlots() {
        RouteDraft answer = new RouteDraft(Intent.CLARIFICATION_ANSWER, Template.UNKNOWN,
                Map.of("product", "精华A"), List.of("product"), null, 0.6d);

        RouteDraft merged = builder.merge(answer, pending());

        assertEquals(Template.COMPARISON, merged.template());
        assertEquals("精华A", merged.slots().get("product"));
        assertEquals(7, merged.slots().get("days"));
        assertTrue(merged.missingSlots().isEmpty());
    }

    @Test
    void explicitDayInQuestionWinsOverBusinessAnchor() {
        // 「11-13 差评」必须查 11-13 当天，不能因为业务锚点是 11-13 就退成 11-12
        java.time.LocalDate min = java.time.LocalDate.parse("2026-10-15");
        java.time.LocalDate max = java.time.LocalDate.parse("2026-11-13");
        java.time.LocalDate anchor = java.time.LocalDate.parse("2026-11-13");
        assertEquals(java.time.LocalDate.parse("2026-11-13"),
                MigratedRoutePlanBuilder.explicitDayIn("演示护肤精华A 11-13 的差评主要在抱怨什么", anchor, min, max));
        assertEquals(java.time.LocalDate.parse("2026-11-12"),
                MigratedRoutePlanBuilder.explicitDayIn("2026-11-12 的差评率", anchor, min, max));
        org.junit.jupiter.api.Assertions.assertNull(
                MigratedRoutePlanBuilder.explicitDayIn("最近 7 天差评率怎么样", anchor, min, max));
        // 越界日期不采用，交给锚点兜底
        org.junit.jupiter.api.Assertions.assertNull(
                MigratedRoutePlanBuilder.explicitDayIn("11-20 的差评率", anchor, min, max));
    }

    @Test
    void newQuestionDoesNotInheritPendingSlots() {
        RouteDraft fresh = new RouteDraft(Intent.NEW_QUESTION, Template.STAT_SUMMARY,
                Map.of("category", "口红"), List.of(), null, 0.9d);

        RouteDraft merged = builder.merge(fresh, pending());

        assertEquals(Template.STAT_SUMMARY, merged.template());
        assertFalse(merged.slots().containsKey("days"));
        assertFalse(merged.slots().containsKey("product"));
        assertEquals("口红", merged.slots().get("category"));
    }

    @Test
    void keepsStillMissingSlotsAndQuestion() {
        RouteDraft answer = new RouteDraft(Intent.CLARIFICATION_ANSWER, Template.COMPARISON,
                Map.of("days", 7), List.of("product"), "要看哪个商品？", 0.6d);

        RouteDraft merged = builder.merge(answer, pending());

        assertFalse(merged.missingSlots().isEmpty());
        assertTrue(merged.needsClarification());
        assertEquals("要看哪个商品？", merged.clarificationQuestion());
    }
}
