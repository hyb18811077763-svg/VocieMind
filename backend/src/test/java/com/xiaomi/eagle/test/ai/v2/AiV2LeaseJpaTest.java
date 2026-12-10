package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiRequestStatus;
import com.xiaomi.eagle.ai.v2.AiRequestStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JPA 条件更新验收：续租必须在同一条 SQL 里用数据库时钟判断原租约是否过期。
 * 覆盖「已过期但扫描器尚未回收」这一原缺陷窗口。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_lease_jpa;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false",
        "voicemind.ai.redis.enabled=false",
        "eagle.ai.v2.recovery-enabled=false"
})
@Transactional
class AiV2LeaseJpaTest {

    @Autowired
    private AiRequestStore store;

    @Test
    void expiredLeaseCannotBeRenewedByJpaConditionUpdate() {
        AiRequestRecord record = insertPending("req-jpa-expired");
        Instant now = Instant.now();
        AiRequestRecord claimed = store.claim(record.getId(), "worker-A", now, now.minusSeconds(5))
                .orElseThrow();
        Instant expiredAt = store.findById(record.getId()).orElseThrow().getLeaseExpiresAt();

        boolean renewed = store.renew(claimed.getId(), "worker-A", claimed.getAttempts(),
                now, now.plusSeconds(60));

        assertFalse(renewed, "过期租约在数据库条件更新中必须被拒绝");
        assertEquals(expiredAt, store.findById(record.getId()).orElseThrow().getLeaseExpiresAt(),
                "拒绝续租不得延长数据库中的到期时间");
    }

    @Test
    void validLeaseCanBeRenewedBySameWorkerAndGeneration() {
        AiRequestRecord record = insertPending("req-jpa-valid");
        Instant now = Instant.now();
        AiRequestRecord claimed = store.claim(record.getId(), "worker-A", now, now.plusSeconds(60))
                .orElseThrow();
        Instant before = claimed.getLeaseExpiresAt();

        assertTrue(store.renew(claimed.getId(), "worker-A", claimed.getAttempts(),
                now, now.plusSeconds(120)));
        Instant after = store.findById(record.getId()).orElseThrow().getLeaseExpiresAt();
        assertTrue(after.isAfter(before));
        assertFalse(store.renew(claimed.getId(), "worker-B", claimed.getAttempts(),
                now, now.plusSeconds(180)));
    }

    private AiRequestRecord insertPending(String requestId) {
        AiRequestRecord record = new AiRequestRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerHash("owner-1");
        record.setSessionId("session-" + requestId);
        record.setRequestId(requestId);
        record.setQuestion("整体最近的负向反馈怎么样");
        record.setLocale("zh-CN");
        record.setDigest("digest-" + requestId);
        record.setBusinessDate("2026-11-25");
        record.setSnapshotVersion("cfg-1");
        record.setStatus(AiRequestStatus.PENDING.name());
        record.setCreatedAt(Instant.now());
        return store.insert(record);
    }
}
