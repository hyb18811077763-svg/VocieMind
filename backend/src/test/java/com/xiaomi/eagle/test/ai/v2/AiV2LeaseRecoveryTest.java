package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiRequestStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 双实例滚动重启回归：
 * - 有效租约不被其他实例回收；
 * - 过期租约只回收一次，旧 worker/代次无法续租或提交终态；
 * - PENDING 只能被一个实例领取。
 */
class AiV2LeaseRecoveryTest {

    @Test
    void validLeaseIsNotReclaimedByRestartingInstance() {
        AiV2Harness h = new AiV2Harness();
        try {
            AiRequestRecord record = pending(h, "req-valid-lease");
            Instant now = Instant.now();
            AiRequestRecord claimed = h.store.claim(record.getId(), "worker-A", now,
                    now.plusSeconds(60)).orElseThrow();

            var report = h.service.recoverOnStartup();

            assertEquals(0, report.interrupted(), "有效租约的 RUNNING 不能被重启实例回收");
            assertEquals("RUNNING", h.record("req-valid-lease").getStatus());
            assertTrue(h.store.finishClaimed(claimed.getId(), "worker-A", claimed.getAttempts(),
                    AiRequestStatus.SUCCEEDED.name(), null, null, "{}", 1, 1, Instant.now()));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void expiredLeaseIsReclaimedOnceAndOldWorkerCannotWrite() {
        AiV2Harness h = new AiV2Harness();
        try {
            AiRequestRecord record = pending(h, "req-expired-lease");
            Instant now = Instant.now();
            AiRequestRecord claimed = h.store.claim(record.getId(), "worker-A", now,
                    now.minusSeconds(30)).orElseThrow();
            int generation = claimed.getAttempts();

            var first = h.service.recoverOnce();
            var second = h.service.recoverOnce();

            assertEquals(1, first.interrupted());
            assertEquals(0, second.interrupted(), "同一过期任务只能被回收一次");
            AiRequestRecord current = h.record("req-expired-lease");
            assertEquals("FAILED", current.getStatus());
            assertEquals("INTERRUPTED", current.getErrorCode());
            // 旧 worker/代次续租与终态都必须失败。
            assertFalse(h.store.renew(claimed.getId(), "worker-A", generation, Instant.now(),
                    Instant.now().plusSeconds(60)));
            assertFalse(h.store.finishClaimed(claimed.getId(), "worker-A", generation,
                    AiRequestStatus.SUCCEEDED.name(), null, null, "{}", 1, 1, Instant.now()));
            List<String> events = AiV2Harness.events(h.journal, claimed.getId());
            assertEquals(1, events.stream().filter("failed"::equals).count(), "终态事件只能有一条");
        } finally {
            h.shutdown();
        }
    }

    @Test
    void pendingCanOnlyBeClaimedOnce() {
        AiV2Harness h = new AiV2Harness();
        try {
            AiRequestRecord record = pending(h, "req-claim-once");
            Instant now = Instant.now();
            assertTrue(h.store.claim(record.getId(), "worker-A", now, now.plusSeconds(60)).isPresent());
            assertEquals(Optional.empty(),
                    h.store.claim(record.getId(), "worker-B", now, now.plusSeconds(60)));
            assertEquals("worker-A", h.record("req-claim-once").getWorkerId());
            assertEquals(1, h.record("req-claim-once").getAttempts());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void expiredButNotYetReclaimedLeaseCannotBeRenewed() {
        AiV2Harness h = new AiV2Harness();
        try {
            AiRequestRecord record = pending(h, "req-expired-renew");
            Instant now = Instant.now();
            // 租约正好等于当前时刻：按严格大于判定为已过期。
            AiRequestRecord claimed = h.store.claim(record.getId(), "worker-A", now, now).orElseThrow();
            int generation = claimed.getAttempts();
            Instant original = h.record("req-expired-renew").getLeaseExpiresAt();
            assertFalse(h.store.renew(claimed.getId(), "worker-A", generation, now, now.plusSeconds(60)),
                    "等于到期时刻必须视为过期，不能让续租复活");
            assertEquals(original, h.record("req-expired-renew").getLeaseExpiresAt(),
                    "续租失败不得延长数据库中的过期时间");
            assertTrue(h.store.reclaimExpired(claimed.getId(), now, "INTERRUPTED", "expired"));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void renewalRequiresSameWorkerAndGeneration() {
        AiV2Harness h = new AiV2Harness();
        try {
            AiRequestRecord record = pending(h, "req-renew");
            Instant now = Instant.now();
            AiRequestRecord claimed = h.store.claim(record.getId(), "worker-A", now,
                    now.plusSeconds(60)).orElseThrow();
            int generation = claimed.getAttempts();
            assertTrue(h.store.renew(claimed.getId(), "worker-A", generation, now, now.plusSeconds(120)));
            assertFalse(h.store.renew(claimed.getId(), "worker-B", generation, now, now.plusSeconds(120)));
            assertFalse(h.store.renew(claimed.getId(), "worker-A", generation + 1, now, now.plusSeconds(120)));
            assertNotNull(h.record("req-renew").getLeaseExpiresAt());
        } finally {
            h.shutdown();
        }
    }

    private static AiRequestRecord pending(AiV2Harness h, String requestId) {
        AiRequestRecord record = new AiRequestRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerHash(AiV2Harness.OWNER);
        record.setSessionId("session-" + requestId);
        record.setRequestId(requestId);
        record.setQuestion("整体最近的负向反馈怎么样");
        record.setLocale("zh-CN");
        record.setDigest("digest-" + requestId);
        record.setBusinessDate(AiV2Harness.BUSINESS_DATE.toString());
        record.setSnapshotVersion("cfg-1");
        record.setStatus(AiRequestStatus.PENDING.name());
        record.setCreatedAt(Instant.now());
        return h.store.insert(record);
    }
}
