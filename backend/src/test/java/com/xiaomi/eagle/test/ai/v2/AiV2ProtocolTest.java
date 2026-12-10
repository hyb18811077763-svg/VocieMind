package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AiV2Exception;
import com.xiaomi.eagle.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V2 协议语义：幂等、单飞、取消、断线重连、补参、重启恢复。
 *
 * <p>全部使用内存事实，不连 MySQL/Redis/DeepSeek；断言的是「协议承诺」而不是实现细节。
 */
class AiV2ProtocolTest {

    private final List<AiV2Harness> harnesses = new ArrayList<>();

    private AiV2Harness harness() {
        AiV2Harness harness = new AiV2Harness();
        harness.service.setDispatcher(harness.executor::run);
        harnesses.add(harness);
        return harness;
    }

    @AfterEach
    void tearDown() {
        harnesses.forEach(AiV2Harness::shutdown);
    }

    @Test
    void sameRequestIdWithSameContentIsIdempotent() {
        AiV2Harness h = harness();
        AiV2Models.Submission first = h.submit("s-1", "req-00000001", "整体最近的负向反馈怎么样");
        AiV2Models.Submission retry = h.submit("s-1", "req-00000001", "整体最近的负向反馈怎么样");

        assertTrue(first.created());
        assertFalse(retry.created(), "同 ID 同内容必须返回原记录");
        assertEquals(first.record().getId(), retry.record().getId());
        assertEquals(1, h.store.size(), "幂等重试不能产生第二条记录");
        assertEquals(1, h.engine.calls.get(), "幂等重试不能再次调用引擎");
        assertEquals("SUCCEEDED", h.record("req-00000001").getStatus());
    }

    @Test
    void sameRequestIdWithDifferentContentConflicts() {
        AiV2Harness h = harness();
        h.submit("s-1", "req-00000002", "整体最近的负向反馈怎么样");

        BusinessException conflict = assertThrows(BusinessException.class,
                () -> h.submit("s-1", "req-00000002", "换个问题：本周物流差评"));
        assertEquals(409, conflict.getCode());
        assertTrue(conflict.getMessage().contains("REQUEST_ID_REUSED"));
    }

    @Test
    void sameSessionOnlyAllowsOneRunningRequest() {
        AiV2Harness h = harness();
        h.service.setDispatcher(id -> {
            // 只入库不执行：保持 PENDING，模拟慢执行。
        });
        h.submit("s-1", "req-00000003", "第一个问题");

        BusinessException busy = assertThrows(BusinessException.class,
                () -> h.submit("s-1", "req-00000004", "第二个问题"));
        assertEquals(409, busy.getCode());
        assertTrue(busy.getMessage().contains("SESSION_BUSY"));

        // 续租只认当前持有者；非持有者不能延长别人的单飞名额。
        assertTrue(h.sessionGate.renew(AiV2Harness.OWNER, "s-1", "req-00000003", 300));
        assertFalse(h.sessionGate.renew(AiV2Harness.OWNER, "s-1", "req-other", 300));

        // 取消后名额释放，第二个请求可以进来：单飞门只挡进行中的请求。
        h.sessionGate.release(AiV2Harness.OWNER, "s-1", "req-00000003");
        h.service.cancel(AiV2Harness.OWNER, "req-00000003", "USER_CANCELLED");
        AiV2Models.Submission second = h.submit("s-1", "req-00000004", "第二个问题");
        assertTrue(second.created());
    }

    @Test
    void differentSessionsRunInParallel() throws Exception {
        AiV2Harness h = new AiV2Harness();
        harnesses.add(h);
        h.engine.block.set(true);
        AiV2Models.Submission first = h.submit("s-a", "req-00000005", "会话 A 的问题");
        assertTrue(h.engine.started.await(3, TimeUnit.SECONDS), "第一个请求应进入引擎");

        // 另一个会话不受单飞限制：收单必须成功（PENDING 或已开始），而不是 409。
        AiV2Models.Submission second = h.submit("s-b", "req-00000006", "会话 B 的问题");
        assertTrue(second.created(), "不同会话必须允许并行");

        h.engine.release.countDown();
        h.awaitUntil(() -> h.record("req-00000006").terminal(), 5_000);
        assertEquals("SUCCEEDED", h.record("req-00000006").getStatus());
        h.awaitUntil(() -> h.record("req-00000005").terminal(), 5_000);
        assertEquals("SUCCEEDED", h.record("req-00000005").getStatus());
        assertEquals(first.record().getSessionId(), "s-a");
    }

    @Test
    void cancelStopsFurtherToolCallsAndNeverEmitsCompleted() throws Exception {
        AiV2Harness h = new AiV2Harness();
        harnesses.add(h);
        h.engine.block.set(true);
        h.engine.tools = List.of("T001");
        h.submit("s-1", "req-00000007", "整体最近的负向反馈怎么样");
        assertTrue(h.engine.started.await(3, TimeUnit.SECONDS));
        // 等执行上下文登记完成再取消，避免全量套件高负载下命中「刚启动尚未登记」的窗口。
        h.awaitUntil(() -> h.registry.active(AiV2Harness.OWNER, "req-00000007"), 3_000);

        AiV2Models.RequestView cancelled = h.service.cancel(AiV2Harness.OWNER, "req-00000007", "USER_CANCELLED");
        assertEquals("CANCELLED", cancelled.state());

        h.engine.release.countDown();
        h.awaitUntil(() -> h.sink.finished.stream().anyMatch(s -> s.contains(":CANCELLED:")), 5_000);

        // 取消之后再尝试工具必须被拒；已发生的调用仍记账，不抹成 0。
        assertFalse(h.engine.toolAllowedAfterCancel.get(), "取消后不得再发起工具调用");
        assertEquals("CANCELLED", h.record("req-00000007").getStatus());
        List<String> events = AiV2Harness.events(h.journal, h.record("req-00000007").getId());
        assertTrue(events.contains("cancelled"));
        assertFalse(events.contains("completed"), "取消后不得再发 completed");
    }

    @Test
    void reconnectReplaysSnapshotAndDeduplicatesBySequence() {
        AiV2Harness h = harness();
        h.submit("s-1", "req-00000008", "整体最近的负向反馈怎么样");
        String id = h.record("req-00000008").getId();
        AiV2Models.RequestView view = h.service.view(h.record("req-00000008"));
        assertTrue(view.terminal(), "终态必须先持久化再给客户端看");

        List<AiV2Models.EventView> live = new ArrayList<>();
        java.util.function.Consumer<AiV2Models.EventView> listener = live::add;
        h.journal.subscribe(id, 0L, listener);
        assertFalse(live.isEmpty(), "新连接必须先补发历史事件");
        List<AiV2Models.EventView> replayed = new ArrayList<>(live);
        long last = replayed.get(replayed.size() - 1).seq();
        h.journal.unsubscribe(id, listener);

        h.journal.append(id, "s-1", "tool_result", java.util.Map.of("tool", "T001"));
        h.journal.append(id, "s-1", "gate_check", java.util.Map.of("passed", true));

        List<AiV2Models.EventView> resumed = new ArrayList<>();
        h.journal.subscribe(id, last, resumed::add);
        assertTrue(resumed.stream().allMatch(e -> e.seq() > last), "续传只允许拿到游标之后的事件");
        assertEquals(2, resumed.size(), "游标之后的两条事件都要补上");

        // 客户端按 seq 去重：重放 + 实时合并后不应有重复序号。
        List<Long> seqs = new ArrayList<>();
        replayed.forEach(e -> seqs.add(e.seq()));
        resumed.forEach(e -> seqs.add(e.seq()));
        assertEquals(seqs.size(), seqs.stream().distinct().count(), "序号必须唯一，客户端才能安全去重");
        assertTrue(view.answer().containsKey("answer"), "snapshot 里必须带已落库答案");
    }

    @Test
    void expiredDraftCannotBeClaimedAgain() {
        java.util.concurrent.atomic.AtomicReference<Instant> clock =
                new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-11-25T08:00:00Z"));
        com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore store =
                new com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore(clock::get, java.time.Duration.ofMinutes(10));
        AiV2Models.ClarificationDraft saved = store.save(new AiV2Models.ClarificationDraft("d-1", "s-1", 1L,
                "查一下这个商品", new AiV2Models.RouteIntent("查一下这个商品", "OVERVIEW", "SKU-1", null, null,
                null, null, false), List.of("sku"), List.of("SKU-1"), 0, clock.get(),
                clock.get().plus(java.time.Duration.ofMinutes(10))));

        clock.set(clock.get().plus(java.time.Duration.ofMinutes(11)));
        AiV2Models.DraftClaim expired = store.claim("s-1", saved.draftId(), saved.version(), clock.get());
        assertEquals(AiV2Models.DraftClaim.Status.EXPIRED, expired.status());

        // 重新生成草案后可以正常领取，且只能领取一次（版本不能复用）。
        AiV2Models.ClarificationDraft fresh = store.save(new AiV2Models.ClarificationDraft("d-2", "s-1", 1L,
                "查一下这个商品", saved.intent(), List.of("sku"), List.of("SKU-1"), 0, clock.get(),
                clock.get().plus(java.time.Duration.ofMinutes(10))));
        AiV2Models.DraftClaim claimed = store.claim("s-1", fresh.draftId(), fresh.version(), clock.get());
        assertTrue(claimed.claimed());
        assertFalse(store.claim("s-1", fresh.draftId(), fresh.version(), clock.get()).claimed());
    }

    @Test
    void unknownSkuReturnsCandidatesAndEndsWithoutEngineCall() {
        AiV2Harness h = harness();
        AiV2Models.SubmitCommand command = new AiV2Models.SubmitCommand("s-1", "req-00000009",
                "看看这个商品 NOPE 的口碑", "zh-CN", AiV2Harness.BUSINESS_DATE, "NOPE", null, "", null, null);
        h.service.submit(AiV2Harness.OWNER, command);

        AiV2Models.RequestView view = h.service.view(h.record("req-00000009"));
        assertEquals("SUCCEEDED", view.state(), "缺参不是失败，本轮应正常结束");
        assertEquals("NEEDS_CLARIFICATION", view.reason());
        assertEquals(0, h.engine.calls.get(), "没有可信商品范围时不得调用模型");
        assertEquals(List.of("SKU-1", "SKU-2"),
                ((java.util.Map<?, ?>) view.answer().get("clarification")).get("candidates"));
        assertTrue(h.drafts.peek("s-1").isPresent(), "必须留下可再次领取的补参草案");
    }

    @Test
    void unauthorizedDatasetIsRejectedBeforePersisting() {
        AiV2Harness h = harness();
        AiV2Models.SubmitCommand command = new AiV2Models.SubmitCommand("s-1", "req-00000010",
                "整体最近的负向反馈怎么样", "zh-CN", AiV2Harness.BUSINESS_DATE, null, "denied-dataset", "", null, null);

        BusinessException forbidden = assertThrows(BusinessException.class,
                () -> h.service.submit(AiV2Harness.OWNER, command));
        assertEquals(403, forbidden.getCode());
        assertEquals(0, h.store.size(), "越权请求不能先落库再后台失败");
    }

    @Test
    void pendingRequestIsReclaimedAfterRestart() {
        AiV2Harness h = harness();
        List<String> dispatched = new CopyOnWriteArrayList<>();
        h.service.setDispatcher(dispatched::add);
        var seeded = h.seed("req-00000011", "PENDING");

        AiV2Models.RecoveryReport report = h.service.recoverOnStartup();
        assertEquals(0, report.interrupted());
        assertEquals(1, report.reclaimed());
        assertTrue(dispatched.contains(seeded.getId()), "PENDING 必须重新入队");

        h.executor.run(seeded.getId());
        assertEquals("SUCCEEDED", h.record("req-00000011").getStatus());
    }

    @Test
    void runningRequestBecomesInterruptedAfterRestart() {
        AiV2Harness h = harness();
        var seeded = h.seed("req-00000012", "RUNNING");

        AiV2Models.RecoveryReport report = h.service.recoverOnStartup();
        assertEquals(1, report.interrupted());
        var record = h.record("req-00000012");
        assertEquals("FAILED", record.getStatus());
        assertEquals("INTERRUPTED", record.getErrorCode());
        assertNotNull(record.getFinishedAt());
        assertTrue(AiV2Harness.events(h.journal, seeded.getId()).contains("failed"));
    }

    @Test
    void draftVersionMismatchRequiresReconfirmation() {
        AiV2Harness h = harness();
        h.drafts.save(new AiV2Models.ClarificationDraft("draft-x", "s-1", 1L, "查一下这个商品",
                new AiV2Models.RouteIntent("查一下这个商品", "OVERVIEW", "SKU-1", null, null, null, null, false),
                List.of("sku"), List.of("SKU-1"), 0, Instant.now(), Instant.now().plusSeconds(600)));

        AiV2Models.SubmitCommand stale = new AiV2Models.SubmitCommand("s-1", "req-00000013",
                "就查这个", "zh-CN", AiV2Harness.BUSINESS_DATE, "SKU-1", null, "", "draft-x", 99L);
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> h.service.submit(AiV2Harness.OWNER, stale));
        assertEquals(409, conflict.getCode());
        assertTrue(conflict.getMessage().contains("DRAFT_VERSION_MISMATCH"));
        assertTrue(h.store.size() == 0, "版本不一致不能落库");
    }
}
