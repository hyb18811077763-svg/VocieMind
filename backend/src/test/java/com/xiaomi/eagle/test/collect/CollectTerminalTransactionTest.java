package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectBatch;
import com.xiaomi.eagle.collect.caifeng.CollectBatchAggregator;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxService;
import com.xiaomi.eagle.collect.caifeng.CollectReconcileService;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.caifeng.CollectTerminalService;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务一验收（可靠性轮）：任务终态、后继任务与批次状态一致提交。
 *
 * <p>覆盖文档要求的故障注入：更新任务后抛异常、写后继 Outbox 后抛异常、并发完成最后两个任务、
 * 前置失败沿依赖链传递、旧数据缺后继事件的对账补写。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.reconcile-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_terminal;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectTerminalTransactionTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectTerminalService terminal;
    @Autowired
    private CollectReconcileService reconcileService;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectOutboxRepository outbox;
    @MockitoSpyBean
    private CollectOutboxService outboxService;
    @MockitoSpyBean
    private CollectBatchAggregator aggregator;

    @BeforeEach
    void clean() {
        // 还原真实行为：每个用例各自注入自己要断言的故障
        org.mockito.Mockito.reset(outboxService, aggregator);
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
    }

    // ------------------------------------------------------------------ 故障注入

    @Test
    void exceptionAfterTaskUpdateRollsBackTaskAndSuccessorEvent() {
        Long batchId = submitChain();
        CollectTask first = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        CollectTask second = tasks.findByBatchIdOrderByIdAsc(batchId).get(1);
        long eventsBefore = outbox.count();

        // 注入点：更新任务终态之后、写后继 Outbox 时抛异常
        org.mockito.Mockito.doThrow(new IllegalStateException("模拟写后继 Outbox 失败"))
                .when(outboxService).enqueueStable(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString());

        assertThrows(IllegalStateException.class, () -> terminal.finish(
                CollectTerminalService.Finish.success(first.getId(), CollectContracts.TASK_SUCCESS,
                        "k-first", 2, 1, "test")));

        assertEquals("DISPATCHED", tasks.findById(first.getId()).orElseThrow().getStatus(),
                "任务终态必须随事务一起回滚");
        assertEquals("PENDING", tasks.findById(second.getId()).orElseThrow().getStatus());
        assertEquals(eventsBefore, outbox.count(), "回滚后不能留下后继事件");
        assertFalse(CollectContracts.TASK_SUCCESS.equals(batches.findById(batchId).orElseThrow().getStatus()));

        // MQ 重投：恢复后重跑一次，只生成一份后继事件
        org.mockito.Mockito.reset(outboxService);
        org.mockito.Mockito.doCallRealMethod().when(outboxService)
                .enqueueStable(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        assertTrue(terminal.finish(CollectTerminalService.Finish.success(first.getId(),
                CollectContracts.TASK_SUCCESS, "k-first", 2, 1, "test")));

        assertEquals("SUCCESS", tasks.findById(first.getId()).orElseThrow().getStatus());
        assertEquals("DISPATCHED", tasks.findById(second.getId()).orElseThrow().getStatus());
        assertEquals(1, eventsOf(second.getId()), "后继任务只能有 1 条派发事件");

        // 再重投一次：任务已终态，不再产生第二条事件
        terminal.finish(CollectTerminalService.Finish.success(first.getId(),
                CollectContracts.TASK_SUCCESS, "k-first", 2, 1, "test"));
        assertEquals(1, eventsOf(second.getId()));
    }

    @Test
    void exceptionAfterSuccessorOutboxWrittenRollsBackBoth() {
        Long batchId = submitChain();
        CollectTask first = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        CollectTask second = tasks.findByBatchIdOrderByIdAsc(batchId).get(1);

        // 注入点：后继 Outbox 已写、汇总批次时抛异常
        org.mockito.Mockito.doThrow(new IllegalStateException("模拟汇总失败"))
                .doCallRealMethod()
                .when(aggregator).aggregateInTransaction(org.mockito.ArgumentMatchers.anyLong());

        assertThrows(IllegalStateException.class, () -> terminal.finish(
                CollectTerminalService.Finish.success(first.getId(), CollectContracts.TASK_SUCCESS,
                        "k-first", 1, 1, "test")));

        assertEquals("DISPATCHED", tasks.findById(first.getId()).orElseThrow().getStatus());
        assertEquals(0, eventsOf(second.getId()), "后继事件必须与任务终态同生共死");
        assertEquals("PENDING", tasks.findById(second.getId()).orElseThrow().getStatus());

        // 重跑：任务终态、后继事件、批次汇总一次提交，且后继事件只有一份
        assertTrue(terminal.finish(CollectTerminalService.Finish.success(first.getId(),
                CollectContracts.TASK_SUCCESS, "k-first", 1, 1, "test")));
        assertEquals("SUCCESS", tasks.findById(first.getId()).orElseThrow().getStatus());
        assertEquals(1, eventsOf(second.getId()));
    }

    @Test
    void concurrentFinalTasksCloseBatchOnce() throws Exception {
        Long batchId = batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "并发收尾",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null),
                        new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", null))))
                .batchId();
        List<CollectTask> children = tasks.findByBatchIdOrderByIdAsc(batchId);
        Long left = children.get(0).getId();
        Long right = children.get(1).getId();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger applied = new AtomicInteger();
        for (Long id : List.of(left, right)) {
            pool.submit(() -> {
                start.await();
                if (terminal.finish(CollectTerminalService.Finish.success(id,
                        CollectContracts.TASK_SUCCESS, "k-" + id, 3, 1, "concurrent"))) {
                    applied.incrementAndGet();
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS), "并发终态提交应在超时前完成");

        assertEquals(2, applied.get());
        CollectBatch batch = batches.findById(batchId).orElseThrow();
        assertEquals("SUCCESS", batch.getStatus(), "两个任务都到终态后批次必须收尾");
        assertEquals(2, batch.getSuccessTasks());
        assertEquals(0, tasks.countByBatchIdAndStatusIn(batchId,
                List.of("PENDING", "DISPATCHED", "RUNNING")));
    }

    @Test
    void predecessorFailureBlocksDependentsRecursively() {
        Long batchId = submitThreeLevelChain();
        List<CollectTask> chain = tasks.findByBatchIdOrderByIdAsc(batchId);
        Long level1 = chain.get(0).getId();
        Long level2 = chain.get(1).getId();
        Long level3 = chain.get(2).getId();

        assertTrue(terminal.finish(CollectTerminalService.Finish.failed(level1,
                "SOURCE_UNREACHABLE", "目标站点不可达", "test")));

        CollectTask second = tasks.findById(level2).orElseThrow();
        CollectTask third = tasks.findById(level3).orElseThrow();
        assertEquals("BLOCKED", second.getStatus());
        assertEquals("PREDECESSOR_FAILED", second.getErrorCode());
        assertTrue(second.getErrorMessage().contains("SOURCE_UNREACHABLE") || second.getErrorMessage().contains("不可达"),
                "阻断原因要能追溯");
        assertEquals("BLOCKED", third.getStatus(), "多级依赖必须沿链传递阻断");
        assertEquals("PREDECESSOR_FAILED", third.getErrorCode());

        CollectBatch batch = batches.findById(batchId).orElseThrow();
        assertEquals("FAILED", batch.getStatus());
        assertEquals(0, tasks.countByBatchIdAndStatusIn(batchId,
                List.of("PENDING", "DISPATCHED", "RUNNING")), "不允许留永久 PENDING 的任务");
    }

    @Test
    void reconcileBackfillsLostSuccessorEventExactlyOnce() {
        Long batchId = submitChain();
        CollectTask first = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        CollectTask second = tasks.findByBatchIdOrderByIdAsc(batchId).get(1);

        // 模拟旧数据：任务终态已落库，但后继事件与批次汇总缺失
        tasks.markFinished(first.getId(), CollectContracts.TASK_SUCCESS, "legacy-key", 4, 1,
                null, null, LocalDateTime.now());
        assertEquals(0, eventsOf(second.getId()));
        assertEquals("PENDING", tasks.findById(second.getId()).orElseThrow().getStatus());

        assertTrue(reconcileService.reconcileBatches() >= 1, "对账应发现需要补写的批次");
        assertEquals("DISPATCHED", tasks.findById(second.getId()).orElseThrow().getStatus());
        assertEquals(1, eventsOf(second.getId()), "补写只能产生一份后继事件");

        // 可重复执行：再跑一次不会多出事件
        reconcileService.reconcileBatches();
        assertEquals(1, eventsOf(second.getId()));
    }

    // ------------------------------------------------------------------ 构造

    private Long eventsOf(Long taskId) {
        return outbox.findAll().stream().filter(o -> taskId.equals(o.getTaskId())).count();
    }

    private Long submitChain() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "两级依赖",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null),
                        new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", "a"))))
                .batchId();
    }

    private Long submitThreeLevelChain() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "三级依赖",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null),
                        new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", "a"),
                        new CollectBatchDtos.SubmitTask("c", "COMMENT", "demo", TARGET, 20, null, "C", "b"))))
                .batchId();
    }
}
