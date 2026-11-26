package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAS 抢占：同一任务只能有一个 claimId 在写。
 *
 * <p>这条如果错了，后面所有结论都不成立——两个消费者同时 Bulk 同一 _id，
 * 一个成功一个 409，而 409 核实逻辑会把"同版同摘要"判成功，看起来风平浪静，
 * 实际上是在用别人的写结果给自己收尾（内容不同时就会互相隔离）。
 */
class OfficialProjectionClaimTest {

    private static final String KEY = "off:douyin:c1";
    private static final long NOW = 1_800_000_000_000L;

    @Test
    @DisplayName("8 个消费者同时抢占同一任务：只有 1 个 CLAIMED")
    void claimIsMutuallyExclusive() throws Exception {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).state(OfficialProjectionStates.PENDING).build());

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger claimed = new AtomicInteger();
        AtomicInteger held = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final String claimId = "c" + i;
            pool.submit(() -> {
                try {
                    start.await();
                    OfficialProjectionStore.Claim result = store.claim(KEY, KEY + ":v1", 1000L, claimId,
                            NOW + 120_000, 6, NOW);
                    if (result == OfficialProjectionStore.Claim.CLAIMED) {
                        claimed.incrementAndGet();
                    } else if (result == OfficialProjectionStore.Claim.HELD_BY_OTHER
                            || result == OfficialProjectionStore.Claim.NOT_CLAIMABLE) {
                        held.incrementAndGet();
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS), "并发抢占超时");
        pool.shutdownNow();

        assertTrue(errors.isEmpty(), "抢占线程异常: " + errors);
        assertEquals(1, claimed.get(), "只能有一个实例抢占成功");
        assertEquals(threads - 1, held.get(), "其余必须明确被拒");
    }

    @Test
    @DisplayName("租约过期后可被接管；原持有者的回写被拒绝（不会把状态打回）")
    void expiredLeaseCanBeTakenOver() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).build());

        assertEquals(OfficialProjectionStore.Claim.CLAIMED,
                store.claim(KEY, KEY + ":v1", 1000L, "A", NOW + 10_000, 6, NOW));
        // 租约未过期：B 抢不到
        assertEquals(OfficialProjectionStore.Claim.HELD_BY_OTHER,
                store.claim(KEY, KEY + ":v1", 1000L, "B", NOW + 50_000, 6, NOW + 2000));
        // 租约过期：B 接管
        assertEquals(OfficialProjectionStore.Claim.CLAIMED,
                store.claim(KEY, KEY + ":v1", 1000L, "B", NOW + 120_000, 6, NOW + 20_000));

        assertFalse(store.markProjected(KEY, KEY + ":v1", "A", 1000L, 1001L, 1000L, false, NOW + 3000),
                "A 已失去租约，不能写状态");
        assertTrue(store.markProjected(KEY, KEY + ":v1", "B", 1000L, 1001L, 1000L, false, NOW + 3000));
        assertEquals(OfficialProjectionStates.PROJECTED, store.get(KEY).state());
    }

    @Test
    @DisplayName("同一 claimId 重复认领是幂等的（消费重投不产生租约抖动）")
    void sameClaimIdReclaimIsIdempotent() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).build());
        assertEquals(OfficialProjectionStore.Claim.CLAIMED,
                store.claim(KEY, KEY + ":v1", 1000L, "A", NOW + 1000, 6, NOW));
        assertEquals(OfficialProjectionStore.Claim.CLAIMED,
                store.claim(KEY, KEY + ":v1", 1000L, "A", NOW + 5000, 6, NOW + 10));
        assertEquals(NOW + 5000, store.get(KEY).task().leaseUntil().longValue());
    }

    @Test
    @DisplayName("Mongo 版本已推进：旧 taskId 的通知作废，不抢也不写")
    void staleNotificationIsRejectedByVersion() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).version(3000L).taskId(KEY + ":v3").build());

        assertEquals(OfficialProjectionStore.Claim.VERSION_MOVED,
                store.claim(KEY, KEY + ":v2", 2000L, "A", NOW + 1000, 6, NOW));
        assertEquals(OfficialProjectionStates.PENDING, store.get(KEY).state());
    }

    @Test
    @DisplayName("永久失败（retryable=false）不允许自动抢占：只能靠对账/人工重登")
    void permanentFailureIsNotClaimable() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).state(OfficialProjectionStates.FAILED)
                .attempts(1).retryable(false).build());
        assertEquals(OfficialProjectionStore.Claim.NOT_CLAIMABLE,
                store.claim(KEY, KEY + ":v1", 1000L, "A", NOW + 1000, 6, NOW));
        assertTrue(store.findDue(NOW, 10).isEmpty(), "不可重试的 FAILED 不进扫描队列");
    }

    @Test
    @DisplayName("PROJECTED 文档不再被抢占")
    void projectedIsDone() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).state(OfficialProjectionStates.PROJECTED).build());
        assertEquals(OfficialProjectionStore.Claim.DONE,
                store.claim(KEY, KEY + ":v1", 1000L, "A", NOW + 1000, 6, NOW));
    }

    @Test
    @DisplayName("findDue 覆盖三种到期来源：PENDING / 可重试 FAILED / 租约过期")
    void findDueCoversAllThreeSources() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc("k-pending").build());
        store.put(ProjectionFixtures.doc("k-failed").state(OfficialProjectionStates.FAILED).nextAttemptAt(NOW - 1).build());
        store.put(ProjectionFixtures.doc("k-leased").state(OfficialProjectionStates.CLAIMED)
                .claimId("X").leaseUntil(NOW - 1).build());
        store.put(ProjectionFixtures.doc("k-future").state(OfficialProjectionStates.PENDING)
                .nextAttemptAt(NOW + 60_000).build());
        store.put(ProjectionFixtures.doc("k-done").state(OfficialProjectionStates.PROJECTED).build());

        List<OfficialProjectionTask> due = store.findDue(NOW, 10);
        assertEquals(3, due.size(), "只应包含到期任务: " + due.stream().map(OfficialProjectionTask::officialKey).toList());
    }

    @Test
    @DisplayName("【历史数据兼容】旧版 off-notifier-* 派发租约仍可被投影器接管；投影器之间照旧互斥")
    void legacyDispatchLeaseStillTakeoverable() {
        InMemoryOfficialProjectionStore store = new InMemoryOfficialProjectionStore();
        store.put(ProjectionFixtures.doc(KEY).state(OfficialProjectionStates.PENDING).build());

        // 只有旧版本通知器才会把 state 写成 CLAIMED + claimId=off-notifier-*（新流程改用 sendClaimId）
        assertEquals(OfficialProjectionStore.Claim.CLAIMED,
                store.claim(KEY, KEY + ":v1", 1000L, "off-notifier-1", NOW + 120_000, 6, NOW));
        assertEquals(OfficialProjectionStore.Claim.CLAIMED,
                store.claim(KEY, KEY + ":v1", 1000L, "proj-1", NOW + 60_000, 6, NOW + 1),
                "存量卡在 PROJ_CLAIMED 的文档必须能被投影器接管，否则消息到了也写不进去");
        assertEquals("proj-1", store.find(KEY).orElseThrow().task().claimId());

        assertEquals(OfficialProjectionStore.Claim.HELD_BY_OTHER,
                store.claim(KEY, KEY + ":v1", 1000L, "proj-2", NOW + 60_000, 6, NOW + 2),
                "投影器之间仍然互斥，只有到期或同 claimId 才能续");
    }
}
