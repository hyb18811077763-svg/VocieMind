package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectArchive;
import com.xiaomi.eagle.collect.caifeng.CollectArchiveRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatch;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectResultService;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.caifeng.HiveArchiveService;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务三验收（可靠性轮）：归档按稳定键重放。
 *
 * <p>Hive 用「按 archive_key 分单元」的内存替身，模型与生产一致：
 * 同一单元重写是覆盖而不是追加，所以重复投递后条数与明细 ID 都不变。
 * 真实 Hive JDBC 由验收脚本覆盖。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.reconcile-interval-ms=3600000",
        "eagle.collect.v3.rocketmq.max-reconsume-times=2",
        "eagle.collect.v3.archive.max-attempts=2",
        "eagle.collect.v3.hive.enabled=true",
        "eagle.collect.v3.hive.verify=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_result;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectResultArchiveTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectResultService resultService;
    @Autowired
    private CollectArchiveRepository archives;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectOutboxRepository outbox;
    @MockitoBean
    private HiveArchiveService hive;

    /** 归档单元 → 该单元的明细 ID（模型：整单元覆盖，不是追加）。 */
    private final Map<String, Set<String>> commentUnits = new HashMap<>();
    private final Map<String, Integer> productUnits = new HashMap<>();
    /** 模拟「只写进去一部分」：少写一条。 */
    private boolean truncateWrite;

    @BeforeEach
    void clean() {
        reset(hive);
        commentUnits.clear();
        productUnits.clear();
        truncateWrite = false;
        outbox.deleteAll();
        archives.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        stubHive();
    }

    private void stubHive() {
        doNothing().when(hive).ensureSchema();
        when(hive.writeProductUnit(anyString(), anyLong(), anyString(), anyLong(), anyString(),
                anyString(), anyInt(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> {
                    productUnits.put(inv.getArgument(2), 1);
                    return 1;
                });
        doAnswer(inv -> {
            String key = inv.getArgument(2);
            @SuppressWarnings("unchecked")
            List<CollectResultMessage.ResultComment> rows =
                    (List<CollectResultMessage.ResultComment>) inv.getArgument(10);
            Set<String> ids = new LinkedHashSet<>();
            int keep = truncateWrite ? Math.max(rows.size() - 1, 0) : rows.size();
            for (int i = 0; i < keep; i++) {
                ids.add(rows.get(i).sourceCommentId());
            }
            commentUnits.put(key, ids);
            return keep;
        }).when(hive).writeCommentUnit(anyString(), anyLong(), anyString(), anyLong(), anyString(),
                anyString(), anyInt(), anyString(), anyString(), anyString(), any());
        when(hive.countUnit(eq(HiveArchiveService.TABLE_COMMENT), anyString(), anyLong(), anyString()))
                .thenAnswer(inv -> (long) commentUnits.getOrDefault(inv.getArgument(3), Set.of()).size());
        when(hive.countUnit(eq(HiveArchiveService.TABLE_PRODUCT), anyString(), anyLong(), anyString()))
                .thenAnswer(inv -> (long) productUnits.getOrDefault(inv.getArgument(3), 0));
        when(hive.commentIdsUnit(anyString(), anyLong(), anyString()))
                .thenAnswer(inv -> new ArrayList<>(commentUnits.getOrDefault(inv.getArgument(2), Set.of())));
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void duplicateDeliveryArchivesOnceAndFinishesTaskOnce() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        CollectResultMessage msg = success(taskId, batchId, "task-" + taskId + "-k1", 1, 1, 2);

        assertEquals(CollectResultService.Outcome.ACK, resultService.handle(msg, 0));
        assertEquals(CollectResultService.Outcome.ACK, resultService.handle(msg, 1));

        assertEquals(1, archives.findAll().size(), "同一 taskId+resultKey+chunk 只能有一条归档台账");
        // 第二次命中 VERIFIED 台账，不再写 Hive：重放不会追加第二份
        verify(hive, times(1)).writeCommentUnit(anyString(), anyLong(), anyString(), anyLong(), anyString(),
                anyString(), anyInt(), anyString(), anyString(), anyString(), any());
        assertEquals(2, commentUnits.values().iterator().next().size(), "重放后单元内容不变");
        CollectTask task = tasks.findById(taskId).orElseThrow();
        assertEquals("SUCCESS", task.getStatus());
        assertEquals(2, task.getArchivedComments());
    }

    @Test
    void chunkedResultFinishesOnlyAfterAllChunksVerified() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        String key = "task-" + taskId + "-k2";

        assertEquals(CollectResultService.Outcome.ACK,
                resultService.handle(success(taskId, batchId, key, 1, 2, 2), 0));
        assertEquals("RUNNING", tasks.findById(taskId).orElseThrow().getStatus(), "分片没齐不得判成功");

        assertEquals(CollectResultService.Outcome.ACK,
                resultService.handle(success(taskId, batchId, key, 2, 2, 3), 0));

        CollectTask task = tasks.findById(taskId).orElseThrow();
        assertEquals("SUCCESS", task.getStatus());
        assertEquals(5, task.getArchivedComments(), "分片条数应累加");
        assertEquals(2, archives.countByTaskIdAndResultKeyAndStatus(taskId, key, "VERIFIED"));
    }

    @Test
    void outOfOrderChunksStillConvergeToSingleSuccess() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        String key = "task-" + taskId + "-k3";

        // 先到 2 号分片、再到 1 号：顺序无关，收齐才成功，且只成功一次
        resultService.handle(success(taskId, batchId, key, 2, 2, 1), 0);
        assertEquals("RUNNING", tasks.findById(taskId).orElseThrow().getStatus());
        resultService.handle(success(taskId, batchId, key, 1, 2, 2), 0);

        assertEquals("SUCCESS", tasks.findById(taskId).orElseThrow().getStatus());
        assertEquals(3, tasks.findById(taskId).orElseThrow().getArchivedComments());
        assertEquals(2, archives.findAll().size(), "两个分片各一条台账，不会多");
    }

    @Test
    void oneFailedTaskMakesBatchPartialAndKeepsSuccessData() {
        Long batchId = batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "部分成功",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null),
                        new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", null))))
                .batchId();
        List<CollectTask> children = tasks.findByBatchIdOrderByIdAsc(batchId);
        Long okId = children.get(0).getId();
        Long badId = children.get(1).getId();

        resultService.handle(success(okId, batchId, "task-" + okId + "-k", 1, 1, 2), 0);
        resultService.handle(new CollectResultMessage(CollectContracts.SCHEMA_VERSION, "evt-bad", batchId, badId,
                CollectContracts.TASK_FAILED, "2026-11-24T18:00:00+08:00", "task-" + badId + "-k", 1, 1,
                "HTTP", null, List.of(),
                new CollectResultMessage.ResultFailure("SOURCE_UNREACHABLE", "连接超时"), null), 0);

        CollectBatch batch = batches.findById(batchId).orElseThrow();
        assertEquals("PARTIAL", batch.getStatus());
        assertEquals(1, batch.getSuccessTasks());
        assertEquals(1, batch.getFailedTasks());
        assertEquals("FAILED", tasks.findById(badId).orElseThrow().getStatus());
        assertEquals("SOURCE_UNREACHABLE", tasks.findById(badId).orElseThrow().getErrorCode());
        assertEquals(2, tasks.findById(okId).orElseThrow().getArchivedComments(), "成功任务原文仍应在归档里");
    }

    @Test
    void partialWriteIsNeverVerifiedAndTaskWaitsForReplay() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        CollectResultMessage msg = success(taskId, batchId, "task-" + taskId + "-k4", 1, 1, 3);

        // Hive 只写进去 2 条（期望 3 条）：条数不符不得 VERIFIED
        truncateWrite = true;
        assertEquals(CollectResultService.Outcome.RECONSUME, resultService.handle(msg, 0));
        CollectArchive ledger = archives.findAll().get(0);
        assertEquals("PENDING", ledger.getStatus());
        assertNotNull(ledger.getLastError());
        // 只写一半：任务停在非终态（DISPATCHED），等重放补齐，绝不判成功
        assertEquals("DISPATCHED", tasks.findById(taskId).orElseThrow().getStatus());

        // 重放：整单元覆盖后条数对得上，才算成功
        truncateWrite = false;
        assertEquals(CollectResultService.Outcome.ACK, resultService.handle(msg, 1));
        assertEquals("VERIFIED", archives.findAll().get(0).getStatus());
        assertEquals("SUCCESS", tasks.findById(taskId).orElseThrow().getStatus());
        assertEquals(3, commentUnits.values().iterator().next().size());
    }

    @Test
    void detailIdMismatchIsNotVerifiedEvenWhenCountMatches() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        String key = "task-" + taskId + "-k5";

        // Hive 里是同样条数、但明细 ID 不同（脏数据）：条数通过、明细不通过
        when(hive.commentIdsUnit(anyString(), anyLong(), anyString()))
                .thenReturn(List.of("x1", "x2"));
        assertEquals(CollectResultService.Outcome.RECONSUME,
                resultService.handle(success(taskId, batchId, key, 1, 1, 2), 0));
        assertEquals("PENDING", archives.findAll().get(0).getStatus());
    }

    @Test
    void conflictingContentForSameArchiveKeyIsRejectedAndLeavesTrail() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        String key = "task-" + taskId + "-k6";

        assertEquals(CollectResultService.Outcome.ACK,
                resultService.handle(success(taskId, batchId, key, 1, 1, 2), 0));
        assertEquals("SUCCESS", tasks.findById(taskId).orElseThrow().getStatus());

        // 同一归档键收到不同内容：任务已终态，迟到消息只留痕，绝不覆盖已核对的数据
        CollectResultMessage conflicting = new CollectResultMessage(CollectContracts.SCHEMA_VERSION,
                "evt-conflict", batchId, taskId, CollectContracts.TASK_SUCCESS, "2026-11-24T18:00:00+08:00",
                key, 1, 1, "HTTP",
                new CollectResultMessage.ResultProduct("1001", "样本商品", "{\"ok\":true}"),
                List.of(new CollectResultMessage.ResultComment("c1", "完全不同的内容", "2026-11-20 10:01:00", 1)),
                null, null);
        assertEquals(CollectResultService.Outcome.ACK, resultService.handle(conflicting, 7));

        assertEquals(2, commentUnits.values().iterator().next().size(), "已核对的归档内容不能被覆盖");
        assertEquals("SUCCESS", tasks.findById(taskId).orElseThrow().getStatus());
    }

    @Test
    void hiveFailureReconsumesThenConvergesToFailed() {
        Long batchId = submit("A", null);
        Long taskId = firstTask(batchId).getId();
        CollectResultMessage msg = success(taskId, batchId, "task-" + taskId + "-k7", 1, 1, 1);

        doThrow(new IllegalStateException("HiveServer2 不可用")).when(hive)
                .writeCommentUnit(anyString(), anyLong(), anyString(), anyLong(), anyString(),
                        anyString(), anyInt(), anyString(), anyString(), anyString(), any());

        assertEquals(CollectResultService.Outcome.RECONSUME, resultService.handle(msg, 0));
        assertEquals(CollectResultService.Outcome.ACK, resultService.handle(msg, 1));

        CollectTask task = tasks.findById(taskId).orElseThrow();
        assertEquals("FAILED", task.getStatus());
        assertEquals("HIVE_ARCHIVE_FAILED", task.getErrorCode());
        assertEquals("FAILED", archives.findAll().get(0).getStatus(), "重试耗尽的台账要留成 FAILED 供对账");
        assertEquals(0, archives.countByTaskIdAndResultKeyAndStatus(taskId, msg.resultKey(), "VERIFIED"));
    }

    // ------------------------------------------------------------------ 构造

    private Long submit(String title, String dependsOn) {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "归档用例",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, title, dependsOn))))
                .batchId();
    }

    private CollectTask firstTask(Long batchId) {
        return tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
    }

    private CollectResultMessage success(Long taskId, Long batchId, String key,
                                         int chunkIndex, int chunkTotal, int comments) {
        List<CollectResultMessage.ResultComment> rows = new ArrayList<>();
        for (int i = 1; i <= comments; i++) {
            rows.add(new CollectResultMessage.ResultComment("c" + i, "评论" + i, "2026-11-20 10:0" + i + ":00", 5));
        }
        return new CollectResultMessage(CollectContracts.SCHEMA_VERSION, "evt-" + taskId + "-" + chunkIndex,
                batchId, taskId, CollectContracts.TASK_SUCCESS, "2026-11-24T18:00:00+08:00", key,
                chunkIndex, chunkTotal, "HTTP",
                new CollectResultMessage.ResultProduct("1001", "样本商品", "{\"ok\":true}"),
                rows, null, null);
    }
}
