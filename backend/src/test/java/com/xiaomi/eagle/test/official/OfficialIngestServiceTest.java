package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.OfficialDocWriter;
import com.xiaomi.eagle.official.OfficialDatasetKeys;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialNlpIngestService;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 接收与落库（5A）的核心语义：版本 CAS、幂等、冲突、非法不落库、PARTIAL/UNKNOWN 可接收。
 *
 * <p>全部用例都不连 Mongo / MySQL：Mongo 用内存原语实现，MySQL 用内存台账，
 * 但版本判定走的是生产代码 {@link OfficialDocWriter}，所以测试的是真实策略而不是替身策略。
 */
class OfficialIngestServiceTest {

    private static final String DATASET = "ds:美妆:official";
    private static final long CLOCK_START = 1_795_313_520_000L;

    private InMemoryOfficialDocStore store;
    private InMemoryOfficialLedger ledger;
    private OfficialNlpIngestService service;
    private AtomicLong clock;

    @BeforeEach
    void setUp() {
        OfficialNlpProperties props = new OfficialNlpProperties();
        props.setEnabled(true);
        props.setDatasetKey(DATASET);
        props.setIndustry("美妆");
        props.setBatchMaxItems(50);
        store = new InMemoryOfficialDocStore();
        ledger = new InMemoryOfficialLedger();
        clock = new AtomicLong(CLOCK_START);
        OfficialDocWriter writer = new OfficialDocWriter(store, clock::get);
        service = new OfficialNlpIngestService(props, writer, ledger);
    }

    private static OfficialNlpDtos.Item item(String cid, String content, String sku, String label, Integer sentiment) {
        return new OfficialNlpDtos.Item(cid, null, content, sku, "2026-11-25 10:12:00", 2, label, sentiment,
                List.of(new OfficialNlpDtos.TagItem("发热严重", 4, "NEGATIVE", "产品体验 / 发热散热 / 发热严重")));
    }

    private static OfficialNlpDtos.BatchRequest batch(String batchId, int resultVersion,
                                                      OfficialNlpDtos.Item... items) {
        return new OfficialNlpDtos.BatchRequest(batchId, "jd", 10, resultVersion, List.of(items));
    }

    @Test
    @DisplayName("同版本同摘要重投：幂等，不重复写 Mongo")
    void sameVersionSamePayloadIsIdempotent() {
        String cid = "100234";
        OfficialNlpDtos.IngestResult first = service.ingest(batch("B-1", 1, item(cid, "主板发热严重", "7002", "差评", -1)));
        assertEquals(1, first.accepted());
        assertEquals(1, store.size());
        assertEquals(1, store.writes());
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", cid);
        long versionAfterFirst = store.get(key).syncVersion();

        OfficialNlpDtos.IngestResult second = service.ingest(batch("B-2", 1, item(cid, "主板发热严重", "7002", "差评", -1)));

        assertEquals("IDEMPOTENT", second.items().get(0).outcome());
        assertEquals(1, second.duplicated());
        assertEquals(0, second.accepted());
        assertEquals(1, store.writes(), "幂等重投不能再写一次");
        assertEquals(1, store.size());
        assertEquals(versionAfterFirst, store.get(key).syncVersion(), "幂等重投不能改 syncTask.version");
    }

    @Test
    @DisplayName("同版本不同内容：CONFLICT，旧结论不被覆盖")
    void sameVersionDifferentContentIsConflict() {
        String cid = "100235";
        service.ingest(batch("B-1", 1, item(cid, "主板发热严重", "7002", "差评", -1)));

        OfficialNlpDtos.IngestResult conflict = service.ingest(
                batch("B-2", 1, item(cid, "其实还好，只是有点热", "7002", "中评", 0)));

        assertEquals("CONFLICT", conflict.items().get(0).outcome());
        assertEquals(1, conflict.conflicted());
        assertEquals(1, store.writes(), "冲突不能写 Mongo");
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", cid);
        assertEquals("主板发热严重", store.get(key).content(), "同版本被拒后必须保留原结论");
        assertTrue(ledger.audits().stream().anyMatch(a -> "CONFLICT".equals(a.outcome())),
                "冲突必须进审计（上游要能查到为什么没生效）");
    }

    @Test
    @DisplayName("旧版本不覆盖新版本：STALE，且不写 Mongo")
    void olderVersionDoesNotOverwriteNewer() {
        String cid = "100236";
        service.ingest(batch("B-5", 5, item(cid, "新版结论：差评", "7002", "差评", -1)));

        OfficialNlpDtos.IngestResult stale = service.ingest(
                batch("B-4", 4, item(cid, "旧版结论：好评", "7002", "好评", 1)));

        assertEquals("STALE", stale.items().get(0).outcome());
        assertEquals(1, stale.stale());
        assertEquals(0, stale.accepted());
        assertEquals(1, store.writes());
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", cid);
        assertEquals(5, store.get(key).resultVersion(), "乱序投递不能把版本打回去");
        assertEquals("新版结论：差评", store.get(key).content());
    }

    @Test
    @DisplayName("更高版本覆盖：UPDATED，syncTask.version 单调递增并指向新 taskId")
    void higherVersionOverwritesAndBumpsVersion() {
        String cid = "100237";
        service.ingest(batch("B-1", 1, item(cid, "初判：中评", "7002", "中评", 0)));
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", cid);
        long v1 = store.get(key).syncVersion();

        clock.addAndGet(5_000L); // 模拟 5 秒后改判
        OfficialNlpDtos.IngestResult second = service.ingest(
                batch("B-2", 2, item(cid, "改判：差评", "7002", "差评", -1)));

        assertEquals("OK", second.items().get(0).outcome());
        assertEquals(1, second.updated());
        assertEquals(2, store.get(key).resultVersion());
        assertTrue(store.get(key).syncVersion() > v1, "新版本号必须更大（external_gte 才能覆盖）");
        assertEquals(OfficialDatasetKeys.taskIdOf(key, 2), store.get(key).taskId());
        assertEquals("PENDING", store.get(key).state(), "落库后应处于待投影状态");
        assertTrue(ledger.audits().stream().anyMatch(a -> a.changedFields() != null
                        && a.changedFields().contains("content")),
                "改判要能看出改了哪个字段");
    }

    @Test
    @DisplayName("非法条目不落库：缺 sourceCommentId 只登记 INVALID 成员")
    void invalidItemIsNotPersisted() {
        OfficialNlpDtos.IngestResult result = service.ingest(batch("B-1", 1,
                new OfficialNlpDtos.Item(null, null, "没有身份的评论", "7002", "2026-11-25 10:12:00", 2,
                        "差评", -1, List.of()),
                item("100238", "正常评论", "7002", "差评", -1)));

        assertEquals(1, result.rejected());
        assertEquals(1, result.accepted());
        assertEquals("INVALID", result.items().get(0).outcome());
        assertNotNull(result.items().get(0).reason());
        assertEquals(1, store.size(), "只有合法那条落库");
        assertEquals(2, ledger.memberCount("B-1"), "非法条目也要在批次成员里留痕，便于上游对账");
    }

    @Test
    @DisplayName("sentiment 与 sentimentLabel 矛盾：INVALID，不落库")
    void contradictorySentimentIsInvalid() {
        OfficialNlpDtos.IngestResult result = service.ingest(batch("B-1", 1,
                item("100239", "看起来是好评但 sentiment=-1", "7002", "好评", -1)));

        assertEquals(1, result.rejected());
        assertEquals(0, store.insertCalls());
        assertEquals(0, store.size());
        assertTrue(result.items().get(0).reason().contains("sentiment"));
    }

    @Test
    @DisplayName("合法 PARTIAL / UNKNOWN 必须能收：落成 quality 标记，不伪装成中评")
    void partialAndUnknownSentimentAreAccepted() {
        OfficialNlpDtos.IngestResult result = service.ingest(batch("B-1", 1,
                item("100240", "上游模型没跑完", "7002", "PARTIAL", null),
                item("100241", "上游没判定情感", "7002", "UNKNOWN", null)));

        assertEquals(2, result.accepted());
        assertEquals(0, result.rejected());
        assertEquals(2, store.size());
        String partialKey = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100240");
        String unknownKey = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100241");
        assertEquals("PARTIAL", store.get(partialKey).quality());
        assertEquals("UNKNOWN", store.get(unknownKey).quality());
        assertEquals(0, store.get(unknownKey).sentiment(), "未判定不能当好评/差评");
    }

    @Test
    @DisplayName("同批次号重投：整批幂等返回，accepted 不再计数")
    void sameBatchReplayIsIdempotentAtBatchLevel() {
        OfficialNlpDtos.IngestResult first = service.ingest(batch("B-9", 1,
                item("100242", "第一条", "7002", "差评", -1),
                item("100243", "第二条", "7002", "好评", 1)));
        assertEquals(2, first.accepted());

        OfficialNlpDtos.IngestResult replay = service.ingest(batch("B-9", 1,
                item("100242", "第一条", "7002", "差评", -1),
                item("100243", "第二条", "7002", "好评", 1)));

        assertEquals(0, replay.accepted());
        assertEquals(2, replay.duplicated());
        assertEquals("DONE", replay.batchState());
        assertEquals(2, ledger.memberCount("B-9"), "重投不能产生重复成员");
        assertEquals(2, store.writes());
    }

    @Test
    @DisplayName("同批次号换内容：409，绝不静默覆盖")
    void sameBatchDifferentContentIsRejected() {
        service.ingest(batch("B-7", 1, item("100244", "原始内容", "7002", "差评", -1)));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.ingest(batch("B-7", 1, item("100244", "被篡改的内容", "7002", "好评", 1))));
        assertEquals(409, e.getCode());
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100244");
        assertEquals("原始内容", store.get(key).content());
    }

    @Test
    @DisplayName("SKU 修正不影响评论身份：commentKey / officialKey 不变")
    void skuCorrectionKeepsIdentity() {
        String cid = "100245";
        service.ingest(batch("B-1", 1, item(cid, "同一评论", "7002", "差评", -1)));
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", cid);

        // 上游只改 SKU（同版本）→ 摘要变化，判 CONFLICT；但 officialKey 必须还是同一个
        OfficialNlpDtos.IngestResult corrected = service.ingest(
                batch("B-2", 1, item(cid, "同一评论", "7003", "差评", -1)));

        assertEquals(key, corrected.items().get(0).officialKey());
        assertEquals("CONFLICT", corrected.items().get(0).outcome());
        assertEquals(1, store.size(), "身份不变的修正不能新建文档");
        assertEquals("off:jd:" + cid, store.get(key).platformCommentId(), "载体幂等键只看 source+sourceCommentId");
    }

    @Test
    @DisplayName("缺 ingestBatchId / 空 results：422，不记账不落库")
    void requestLevelContractViolations() {
        BusinessException noBatch = assertThrows(BusinessException.class,
                () -> service.ingest(new OfficialNlpDtos.BatchRequest(" ", "jd", 10, 1,
                        List.of(item("1", "x", "7002", "中评", 0)))));
        assertEquals(422, noBatch.getCode());

        BusinessException empty = assertThrows(BusinessException.class,
                () -> service.ingest(new OfficialNlpDtos.BatchRequest("B-1", "jd", 10, 1, List.of())));
        assertEquals(422, empty.getCode());
        assertEquals(0, store.insertCalls());
    }

    @Test
    @DisplayName("无标签/无 SKU 的结论也必须能收（不因字段可选而拒收）")
    void minimalItemIsAccepted() {
        OfficialNlpDtos.Item minimal = new OfficialNlpDtos.Item("100246", null, "只有正文和情感", null,
                "2026-11-25T10:12:00", null, null, -1, null);
        OfficialNlpDtos.IngestResult result = service.ingest(batch("B-1", 1, minimal));

        assertEquals(1, result.accepted());
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100246");
        assertNotNull(store.get(key));
        assertTrue(store.get(key).tags().isEmpty());
        assertNull(store.get(key).sku());
        assertFalse(result.items().isEmpty());
    }
}
