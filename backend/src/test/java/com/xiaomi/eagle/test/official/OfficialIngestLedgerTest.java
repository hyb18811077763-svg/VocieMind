package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.JpaOfficialIngestLedger;
import com.xiaomi.eagle.official.OfficialChangeAuditRepository;
import com.xiaomi.eagle.official.OfficialDocWriter;
import com.xiaomi.eagle.official.OfficialIngestBatchRepository;
import com.xiaomi.eagle.official.OfficialIngestItemRepository;
import com.xiaomi.eagle.official.OfficialIngestLedger;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialNlpIngestService;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MySQL 台账（三张表）的真实行为：唯一键幂等、续做补登、审计落库。
 *
 * <p>用 {@code @DataJpaTest}（嵌入式 H2 + 真实 JPA 映射）而不是全量 {@code @SpringBootTest}：
 * 这里要验证的是 DDL/实体/唯一键，不需要 ES/Mongo/RocketMQ 的上下文。
 *
 * <p>唯一的假件是 Mongo 存储（{@link InMemoryOfficialDocStore}），MySQL 侧全部是真表。
 */
@DataJpaTest
@Import(JpaOfficialIngestLedger.class)
class OfficialIngestLedgerTest {

    private static final String DATASET = "ds:美妆:official";

    @Autowired
    private JpaOfficialIngestLedger ledger;

    @Autowired
    private OfficialIngestBatchRepository batchRepository;

    @Autowired
    private OfficialIngestItemRepository itemRepository;

    @Autowired
    private OfficialChangeAuditRepository auditRepository;

    private static OfficialIngestLedger.Member member(String batchId, int index, String eventId) {
        return new OfficialIngestLedger.Member(batchId, index, eventId, "off:ds:美妆:official:abc123456789",
                "off:ds:美妆:official:abc123456789:v1", "jd", "1000" + index, 1, "hash-" + eventId,
                "OK", "新建 v1", true);
    }

    private static OfficialNlpDtos.BatchRequest request(String batchId, int resultVersion, String... cids) {
        List<OfficialNlpDtos.Item> items = new java.util.ArrayList<>();
        for (String cid : cids) {
            items.add(new OfficialNlpDtos.Item(cid, null, "正文-" + cid, "7002", "2026-11-25 10:12:00", 2,
                    "差评", -1, List.of()));
        }
        return new OfficialNlpDtos.BatchRequest(batchId, "jd", 10, resultVersion, items);
    }

    private static OfficialNlpIngestService service(InMemoryOfficialDocStore store, OfficialIngestLedger target) {
        OfficialNlpProperties props = new OfficialNlpProperties();
        props.setEnabled(true);
        props.setDatasetKey(DATASET);
        props.setIndustry("美妆");
        props.setBatchMaxItems(50);
        OfficialDocWriter writer = new OfficialDocWriter(store, () -> 1_795_313_520_000L);
        return new OfficialNlpIngestService(props, writer, target);
    }

    @Test
    @DisplayName("批次台账：同批次号 + 同摘要 = 幂等；同批次号 + 换内容 = 409")
    void registerIsIdempotentAndRejectsHashMismatch() {
        OfficialIngestLedger.Registration first = ledger.register("B-1", "hash-a", DATASET, "jd", 10, 1, 2);
        assertFalse(first.duplicate());
        assertFalse(first.resumed());
        assertEquals(1, batchRepository.count());

        BusinessException conflict = assertThrows(BusinessException.class,
                () -> ledger.register("B-1", "hash-b", DATASET, "jd", 10, 1, 2));
        assertEquals(409, conflict.getCode());
    }

    @Test
    @DisplayName("已完成批次重投：duplicate=true，不再续做")
    void finishedBatchReplayIsDuplicate() {
        ledger.register("B-2", "hash", DATASET, "jd", 10, 1, 2);
        ledger.finish("B-2", new OfficialIngestLedger.Counters(2, 0, 0, 0, 0, 0), "DONE", null);

        OfficialIngestLedger.Registration replay = ledger.register("B-2", "hash", DATASET, "jd", 10, 1, 2);

        assertTrue(replay.duplicate());
        assertFalse(replay.resumed());
        assertEquals("DONE", replay.state());
    }

    @Test
    @DisplayName("补偿重投不产生重复成员：eventId 唯一键 + 续做只补缺失行")
    void compensationDoesNotDuplicateMembers() {
        ledger.register("B-3", "hash", DATASET, "jd", 10, 1, 3);
        assertTrue(ledger.addMember(member("B-3", 0, "evt-0")));
        assertTrue(ledger.addMember(member("B-3", 1, "evt-1")));
        assertFalse(ledger.addMember(member("B-3", 0, "evt-0")), "同 eventId 不能再插一行");
        assertEquals(2, ledger.memberCount("B-3"));

        // 模拟"上次登记中断"：批次仍为 RECEIVED，同批次号重投 → 续做
        OfficialIngestLedger.Registration resumed = ledger.register("B-3", "hash", DATASET, "jd", 10, 1, 3);
        assertTrue(resumed.resumed());
        assertEquals(1, resumed.resumes());

        assertFalse(ledger.addMember(member("B-3", 0, "evt-0")));
        assertFalse(ledger.addMember(member("B-3", 1, "evt-1")));
        assertTrue(ledger.addMember(member("B-3", 2, "evt-2")));

        assertEquals(3, ledger.memberCount("B-3"));
        assertEquals(3, itemRepository.countByIngestBatchId("B-3"));
    }

    @Test
    @DisplayName("Mongo 已写但 MySQL 登记中断：重投同一批次号可恢复，成员不重复")
    void serviceRecoversWhenLedgerFailsAfterMongoWrite() {
        InMemoryOfficialDocStore store = new InMemoryOfficialDocStore();
        OfficialNlpDtos.BatchRequest request = request("B-4", 1, "100401", "100402");

        // 第 2 次 addMember 抛异常，模拟"成员登记中断"
        OfficialNlpIngestService failing = service(store, new FailingLedger(ledger, 2));
        BusinessException e = assertThrows(BusinessException.class, () -> failing.ingest(request));
        assertEquals(503, e.getCode());
        assertEquals(2, store.size(), "Mongo 侧两条都写成功了（真源不能因为台账失败而回滚）");
        assertEquals("PARTIAL", ledger.view("B-4").orElseThrow().state());

        // 补偿重投：同一 ingestBatchId + 同一内容
        OfficialNlpDtos.IngestResult recovered = service(store, ledger).ingest(request);

        assertEquals(2, recovered.duplicated(), "Mongo 里同版本同摘要 → 幂等");
        assertEquals(2, ledger.memberCount("B-4"), "补登不能产生重复成员");
        assertEquals(2, itemRepository.countByIngestBatchId("B-4"));
        assertEquals("DONE", ledger.view("B-4").orElseThrow().state());
        assertEquals(2, store.writes(), "恢复过程不能再写 Mongo");
    }

    @Test
    @DisplayName("审计与批次计数落库：能按批次/评论查回关键变更")
    void auditAndCountersArePersisted() {
        ledger.register("B-5", "hash", DATASET, "jd", 10, 2, 1);
        ledger.finish("B-5", new OfficialIngestLedger.Counters(1, 0, 1, 0, 0, 0), "DONE", null);

        assertEquals(1, batchRepository.findByIngestBatchId("B-5").orElseThrow().getDuplicated());

        ledger.audit(new OfficialIngestLedger.Audit("off:ds:美妆:official:xyz", "off:ds:美妆:official:xyz:v2",
                DATASET, "B-5", "evt-x", "100500", 1, 2, "OK", "sentiment,content"));

        assertEquals(1, auditRepository.findByIngestBatchIdOrderByIdAsc("B-5").size());
        assertEquals("sentiment,content",
                auditRepository.findByOfficialKeyOrderByIdDesc("off:ds:美妆:official:xyz").get(0).getChangedFields());
    }

    @Test
    @DisplayName("无 Mongo 写入时非法条目也不会进真源（批次仍完整登记）")
    void invalidItemsAreLedgeredButNotStored() {
        InMemoryOfficialDocStore store = new InMemoryOfficialDocStore();
        OfficialIngestLedger gateway = ledger;
        OfficialNlpIngestService svc = service(store, gateway);

        OfficialNlpDtos.IngestResult result = svc.ingest(new OfficialNlpDtos.BatchRequest("B-6", "jd", 10, 1,
                List.of(new OfficialNlpDtos.Item("", null, "缺身份", "7002", "2026-11-25 10:12:00", 2,
                        "差评", -1, List.of()))));

        assertEquals(1, result.rejected());
        assertEquals(0, store.size());
        assertEquals("PARTIAL", ledger.view("B-6").orElseThrow().state());
        assertEquals(1, ledger.memberCount("B-6"));
    }

    /** 在第 N 次 addMember 时抛异常，模拟"写 Mongo 成功、MySQL 登记中断"。 */
    private static final class FailingLedger implements OfficialIngestLedger {

        private final OfficialIngestLedger delegate;
        private final int failAt;
        private int calls;

        private FailingLedger(OfficialIngestLedger delegate, int failAt) {
            this.delegate = delegate;
            this.failAt = failAt;
        }

        @Override
        public Registration register(String ingestBatchId, String requestHash, String datasetKey, String source,
                                     Integer govVersion, int resultVersion, int total) {
            return delegate.register(ingestBatchId, requestHash, datasetKey, source, govVersion, resultVersion, total);
        }

        @Override
        public boolean addMember(Member member) {
            calls++;
            if (calls == failAt) {
                throw new IllegalStateException("模拟 MySQL 登记中断");
            }
            return delegate.addMember(member);
        }

        @Override
        public void audit(Audit audit) {
            delegate.audit(audit);
        }

        @Override
        public void finish(String ingestBatchId, Counters counters, String state, String message) {
            delegate.finish(ingestBatchId, counters, state, message);
        }

        @Override
        public void markPartial(String ingestBatchId, String message) {
            delegate.markPartial(ingestBatchId, message);
        }

        @Override
        public Optional<OfficialNlpDtos.BatchView> view(String ingestBatchId) {
            return delegate.view(ingestBatchId);
        }

        @Override
        public List<Member> members(String ingestBatchId) {
            return delegate.members(ingestBatchId);
        }

        @Override
        public long memberCount(String ingestBatchId) {
            return delegate.memberCount(ingestBatchId);
        }
    }
}
