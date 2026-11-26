package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.RouteHints;
import com.xiaomi.eagle.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两个入口共用草案补参的范围合并（文档第三节）。
 *
 * <p>补参最容易出的问题是「点了商品，日期/平台被悄悄改了」：
 * 草案里记的是上一轮的范围，新提交带的是本轮页面筛选，合并顺序错了就会出现
 * 「补参后回答的范围和补参前不是一回事」。这里逐条钉住：
 * 用户本轮显式给的值优先，草案里已确认的值兜底，草案只能用一次（原子领取），
 * 跨会话/旧版本一律拒绝。
 */
class AiV2DraftScopeTest {

    private final AiV2Harness harness = new AiV2Harness();

    @AfterEach
    void tearDown() {
        harness.shutdown();
    }

    @Test
    void supplementKeepsConfirmedSkuAndRangeAndTakesNewPlatforms() {
        String session = "sess-draft";
        AiV2Models.ClarificationDraft draft = harness.drafts.save(draft(session, 1L,
                new AiV2Models.RouteIntent("SKU-1 最近的评论", "OVERVIEW", "SKU-1", null, "demo",
                        LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 25), false)));

        // 补参提交：不带 sku（保留草案已确认的商品），带本轮平台筛选与锁定日期段
        AiV2Models.SubmitCommand command = new AiV2Models.SubmitCommand(session, "req-draft-1",
                "SKU-1 最近的评论", "zh-CN", null, null, "demo", "", draft.draftId(), draft.version(),
                LocalDate.of(2026, 11, 24), LocalDate.of(2026, 11, 24), List.of("http", "douyin"));
        AiV2Models.Submission submission = harness.service.submit(AiV2Harness.OWNER, command);

        AiV2Models.RouteIntent merged = RouteHints.decode(submission.record().getRouteHintJson(),
                submission.record());
        assertEquals("SKU-1", merged.sku(), "草案里已确认的商品必须留住");
        assertEquals(List.of("http", "douyin"), merged.platforms(), "本轮页面平台筛选必须进范围");
        assertEquals(LocalDate.of(2026, 11, 24), merged.startDate());
        assertEquals(LocalDate.of(2026, 11, 24), merged.endDate());
        assertTrue(merged.rangeLocked(), "from/to 是用户锁定范围，重复提交仍按锁定比较冲突");
    }

    @Test
    void draftCanOnlyBeClaimedOnce() throws InterruptedException {
        String session = "sess-draft-2";
        AiV2Models.ClarificationDraft draft = harness.drafts.save(draft(session, 1L, baseIntent()));

        harness.service.submit(AiV2Harness.OWNER, supplement(session, "req-draft-2a", draft, 1L));
        // 等第一轮跑完再点第二次：否则会先被会话闸门挡住（那是另一条规则，由连点测试覆盖）
        harness.awaitUntil(() -> harness.record("req-draft-2a").terminal(), 5_000);

        BusinessException error = assertThrows(BusinessException.class, () -> harness.service.submit(
                AiV2Harness.OWNER, supplement(session, "req-draft-2b", draft, 1L)));
        assertTrue(error.getMessage().contains("DRAFT_NOT_FOUND"), error.getMessage());
    }

    @Test
    void draftFromAnotherSessionIsRejected() {
        AiV2Models.ClarificationDraft draft = harness.drafts.save(draft("sess-owner", 1L, baseIntent()));

        BusinessException error = assertThrows(BusinessException.class, () -> harness.service.submit(
                AiV2Harness.OWNER, supplement("sess-other", "req-draft-3", draft, 1L)));

        assertTrue(error.getMessage().contains("DRAFT_NOT_FOUND"), "跨会话草案不许被领取：" + error.getMessage());
    }

    @Test
    void staleDraftVersionIsRejected() {
        String session = "sess-draft-4";
        AiV2Models.ClarificationDraft draft = harness.drafts.save(draft(session, 3L, baseIntent()));

        BusinessException error = assertThrows(BusinessException.class, () -> harness.service.submit(
                AiV2Harness.OWNER, supplement(session, "req-draft-4", draft, 2L)));

        assertTrue(error.getMessage().contains("DRAFT_VERSION_MISMATCH"), error.getMessage());
    }

    @Test
    void expiredDraftIsRejectedInsteadOfBecomingANewTask() {
        String session = "sess-draft-5";
        AiV2Models.ClarificationDraft draft = harness.drafts.save(new AiV2Models.ClarificationDraft("d-exp",
                session, 1L, "SKU-1 最近的评论", baseIntent(), List.of("sku"), List.of("SKU-1"), 0,
                Instant.now().minusSeconds(3600), Instant.now().minusSeconds(60)));

        BusinessException error = assertThrows(BusinessException.class, () -> harness.service.submit(
                AiV2Harness.OWNER, supplement(session, "req-draft-5", draft, 1L)));

        assertTrue(error.getMessage().contains("DRAFT_EXPIRED"), error.getMessage());
    }

    // ------------------------------------------------------------------ 夹具

    private AiV2Models.ClarificationDraft draft(String session, long version, AiV2Models.RouteIntent intent) {
        return new AiV2Models.ClarificationDraft("d-" + session, session, version, intent.question(), intent,
                List.of("sku"), List.of("SKU-1"), 0, Instant.now(), Instant.now().plusSeconds(600));
    }

    private AiV2Models.RouteIntent baseIntent() {
        return new AiV2Models.RouteIntent("SKU-1 最近的评论", "OVERVIEW", "SKU-1", null, "demo",
                LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 25), false);
    }

    private AiV2Models.SubmitCommand supplement(String session, String requestId,
                                                AiV2Models.ClarificationDraft draft, long version) {
        return new AiV2Models.SubmitCommand(session, requestId, "SKU-1 最近的评论", "zh-CN", null, null,
                "demo", "", draft.draftId(), version, null, null, List.of());
    }
}
