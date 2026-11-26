package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectArchiveRepository;
import com.xiaomi.eagle.collect.caifeng.CollectAuditRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectCompensationService;
import com.xiaomi.eagle.collect.caifeng.CollectCoverage;
import com.xiaomi.eagle.collect.caifeng.CollectCoverageRepository;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectResultService;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.caifeng.CollectTerminalService;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import com.xiaomi.eagle.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务二验收：业务执行版本与人工补偿。
 *
 * <p>要证明三件事：并发补偿只有一次生效；补偿沿用原批次/任务/范围并换版本；
 * 旧版本的迟到结果不会污染当前归档、也不会翻转状态。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.scheduler-enabled=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_comp;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectCompensationTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=9201";

    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectCompensationService compensationService;
    @Autowired
    private CollectTerminalService terminal;
    @Autowired
    private CollectResultService resultService;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private CollectCoverageRepository coverages;
    @Autowired
    private CollectArchiveRepository archives;
    @Autowired
    private CollectAuditRepository audits;
    @Autowired
    private com.xiaomi.eagle.repository.ProductRepository products;

    @AfterEach
    void clean() {
        archives.deleteAll();
        coverages.deleteAll();
        audits.deleteAll();
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        products.deleteAll();
    }

    @Test
    void compensationKeepsBatchAndRangeAndBumpsVersion() {
        CollectTask task = failedTaskWithAttempt(5);
        CollectCoverage cover = coverage(task, CollectCoverage.GAP);

        CollectBatchDtos.CompensateResponse response = compensationService.compensate(
                task.getId(), 1, "数据源已恢复，重跑 23 日", "admin");

        assertEquals(2, response.executionVersion());
        assertEquals(task.getBatchId(), response.batchId(), "沿用原批次");
        CollectTask after = tasks.findById(task.getId()).orElseThrow();
        assertEquals("DISPATCHED", after.getStatus());
        assertEquals(2, after.getExecutionVersion());
        assertEquals(1, after.getAttempt(), "自动重试额度重置：只算本次派发，不继承上一轮耗尽的 5 次");
        assertEquals(task.getScopeKey(), after.getScopeKey());
        assertEquals(task.getBizDate(), after.getBizDate());
        assertEquals(CollectCoverage.PLANNED, coverages.findById(cover.getId()).orElseThrow().getStatus());
        // 首次派发 1 条 + 补偿派发 1 条；补偿那条的 ID 由「任务 + 新版本」确定性派生
        assertEquals(2, outbox.count(), "首次派发与补偿派发各一条");
        assertTrue(outbox.findAll().stream().map(o -> o.getEventId()).toList().contains(
                java.util.UUID.nameUUIDFromBytes(("compensate:" + task.getId() + ":2")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString()),
                "补偿派发事件 ID 由任务与版本确定性派生");
        assertEquals(1, audits.findByKindOrderByIdAsc("COMPENSATED").size(), "补偿留档");
        assertTrue(audits.findByKindOrderByIdAsc("COMPENSATED").get(0).getDetail().contains("v1 → v2"));
    }

    @Test
    void concurrentCompensationOnlyAppliesOnce() throws Exception {
        CollectTask task = failedTask();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger conflict = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    compensationService.compensate(task.getId(), 1, "并发补偿", "admin");
                    ok.incrementAndGet();
                } catch (BusinessException e) {
                    conflict.incrementAndGet();
                } catch (Exception e) {
                    conflict.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertEquals(1, ok.get(), "只有一个能生效");
        assertEquals(1, conflict.get());
        assertEquals(2, tasks.findById(task.getId()).orElseThrow().getExecutionVersion(), "版本只 +1");
    }

    @Test
    void versionMismatchAndNonFailedTaskAreRejected() {
        CollectTask task = failedTask();
        BusinessException wrongVersion = assertThrows(BusinessException.class,
                () -> compensationService.compensate(task.getId(), 7, "版本不对", "admin"));
        assertTrue(wrongVersion.getMessage().contains("版本冲突"));

        // 已经二次失败的任务：状态不是终态失败时不能补偿
        CollectTask pending = tasks.findById(task.getId()).orElseThrow();
        pending.setStatus("RUNNING");
        tasks.saveAndFlush(pending);
        BusinessException notFailed = assertThrows(BusinessException.class,
                () -> compensationService.compensate(task.getId(), 1, "还在跑", "admin"));
        assertTrue(notFailed.getMessage().contains("不能补偿"));
    }

    @Test
    void staleVersionResultIsIgnoredAndAudited() {
        CollectTask task = failedTask();
        compensationService.compensate(task.getId(), 1, "数据源恢复", "admin");
        CollectTask v2 = tasks.findById(task.getId()).orElseThrow();
        assertEquals(2, v2.getExecutionVersion());

        CollectResultService.Outcome outcome = resultService.handle(result(task, 1, "task-old"), 0);

        assertEquals(CollectResultService.Outcome.ACK, outcome);
        assertEquals("DISPATCHED", tasks.findById(task.getId()).orElseThrow().getStatus(),
                "旧版本结果不得翻转状态");
        assertEquals(0, archives.count(), "旧版本结果不得写归档台账");
        assertEquals(1, audits.findByKindOrderByIdAsc("LATE_RESULT").size());
        assertTrue(audits.findByKindOrderByIdAsc("LATE_RESULT").get(0).getDetail()
                .contains("messageVersion=1 currentVersion=2"));
    }

    @Test
    void secondFailureCanBeCompensatedAgain() {
        CollectTask task = failedTask();
        compensationService.compensate(task.getId(), 1, "第一次补偿", "admin");
        terminal.finish(CollectTerminalService.Finish.failed(task.getId(), "SOURCE_UNREACHABLE", "又失败了", "test"));

        CollectBatchDtos.CompensateResponse again = compensationService.compensate(
                task.getId(), 2, "第二次补偿", "admin");
        assertEquals(3, again.executionVersion());
        assertEquals(2, audits.findByKindOrderByIdAsc("COMPENSATED").size());
        assertTrue(outbox.findAll().stream().map(o -> o.getEventId())
                .toList().contains(java.util.UUID.nameUUIDFromBytes(("compensate:" + task.getId() + ":3")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString()),
                "第二次补偿产生新版派发事件");
    }

    // ------------------------------------------------------------------ 工具

    /** 建一条普通任务并把它判成失败，作为补偿的输入。 */
    private CollectTask failedTask() {
        return failedTaskWithAttempt(1);
    }

    private CollectTask failedTaskWithAttempt(int attempt) {
        com.xiaomi.eagle.entity.Product product = new com.xiaomi.eagle.entity.Product();
        product.setSku("9301");
        product.setTitle("测试商品 9301");
        product.setCreatedAt(LocalDateTime.now());
        products.saveAndFlush(product);
        CollectBatchDtos.SubmitBatchRequest request = new CollectBatchDtos.SubmitBatchRequest(
                "补偿验收", null, List.of(new CollectBatchDtos.SubmitTask(null, "COMMENT", "demo", TARGET,
                        20, product.getId(), "测试商品", null)));
        CollectBatchDtos.SubmitBatchResponse submit = batchService.submit(request);
        Long taskId = submit.taskIds().values().iterator().next();
        CollectTask task = tasks.findById(taskId).orElseThrow();
        task.setScopeKey("JD|" + product.getId() + "|COMMENT");
        task.setProductId(product.getId());
        task.setBizDate(java.time.LocalDate.of(2026, 11, 23));
        tasks.saveAndFlush(task);
        task.setAttempt(attempt);
        tasks.saveAndFlush(task);
        terminal.finish(CollectTerminalService.Finish.failed(taskId, "SOURCE_UNREACHABLE", "源站 503", "test"));
        assertNotNull(tasks.findById(taskId).orElseThrow().getFinishedAt());
        return tasks.findById(taskId).orElseThrow();
    }

    private CollectCoverage coverage(CollectTask task, String status) {
        CollectCoverage cover = new CollectCoverage();
        cover.setScopeKey(task.getScopeKey());
        cover.setPlatform("JD");
        cover.setProductId(task.getProductId());
        cover.setTaskType("COMMENT");
        cover.setBizDate(task.getBizDate());
        cover.setTaskId(task.getId());
        cover.setBatchId(task.getBatchId());
        cover.setStatus(status);
        cover.setPlannedAt(LocalDateTime.now());
        return coverages.saveAndFlush(cover);
    }

    private CollectResultMessage result(CollectTask task, int version, String resultKey) {
        return new CollectResultMessage(CollectContracts.SCHEMA_VERSION, "evt-" + resultKey,
                task.getBatchId(), task.getId(), CollectContracts.TASK_SUCCESS,
                OffsetDateTime.now(CollectContracts.BUSINESS_ZONE).toString(), resultKey, 1, 1, "HTTP",
                new CollectResultMessage.ResultProduct("9301", "测试商品", "{}"),
                List.of(new CollectResultMessage.ResultComment("c1", "内容", "2026-11-23 10:00:00", 5)),
                null, null, version);
    }
}
