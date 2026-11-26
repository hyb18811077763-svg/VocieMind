package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectAuditRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRecoveryService;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.micrawler.CollectExecution;
import com.xiaomi.eagle.collect.micrawler.CollectExecutionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 任务三验收：周期扫描的两类信号与每轮上限。
 *
 * <p>「派出去没人领」和「领了之后崩溃」是两件事，扫描必须都能识别；同时每轮只处理
 * 预算内的条数，积压时不能让一个 tick 把整张表刷一遍。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.scheduler-enabled=false",
        "eagle.collect.v3.recovery-max-per-round=2",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_recovery_scan;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectRecoveryScanTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=9501";

    @Autowired
    private CollectTaskRecoveryService recovery;
    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private CollectExecutionRepository executions;
    @Autowired
    private CollectAuditRepository audits;

    @BeforeEach
    void clean() {
        executions.deleteAll();
        audits.deleteAll();
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
    }

    @Test
    void unclaimedTaskAndStaleExecutionAreBothRedispatched() {
        CollectTask unclaimed = submit("unclaimed");
        markDispatchedLongAgo(unclaimed);

        CollectTask crashed = submit("crashed");
        markDispatchedLongAgo(crashed);
        CollectExecution execution = new CollectExecution();
        execution.setTaskId(crashed.getId());
        execution.setBatchId(crashed.getBatchId());
        execution.setExecutionVersion(1);
        execution.setGeneration(1);
        execution.setEventId("evt-crashed");
        execution.setStatus("RUNNING");
        execution.setAttempts(1);
        execution.setStartedAt(LocalDateTime.now().minusMinutes(5));
        execution.setHeartbeatAt(LocalDateTime.now().minusMinutes(4));
        execution.setLeaseUntil(LocalDateTime.now().minusMinutes(3));
        executions.saveAndFlush(execution);

        recovery.tick();

        assertEquals("DISPATCHED", tasks.findById(unclaimed.getId()).orElseThrow().getStatus());
        assertEquals(2, audits.findByKindOrderByIdAsc("TASK_REDISPATCHED").size(), "两类信号各留一条重派记录");
        assertEquals(1, audits.findByKindOrderByIdAsc("TASK_REDISPATCHED").stream()
                .filter(a -> a.getTaskId().equals(crashed.getId())).count());
    }

    @Test
    void perRoundBudgetCapsTotalRedispatches() {
        for (int i = 0; i < 5; i++) {
            markDispatchedLongAgo(submit("task-" + i));
        }

        recovery.tick();
        assertEquals(2, audits.findByKindOrderByIdAsc("TASK_REDISPATCHED").size(), "一轮只处理 2 条");

        recovery.tick();
        assertEquals(4, audits.findByKindOrderByIdAsc("TASK_REDISPATCHED").size());
        recovery.tick();
        assertEquals(5, audits.findByKindOrderByIdAsc("TASK_REDISPATCHED").size(), "处理完不重复派发");
    }

    private CollectTask submit(String clientKey) {
        Long batchId = batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "恢复扫描用例",
                        List.of(new CollectBatchDtos.SubmitTask(clientKey, "COMMENT", "demo", TARGET, 20, null,
                                "A", null))))
                .batchId();
        return tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
    }

    private void markDispatchedLongAgo(CollectTask task) {
        task.setStatus("DISPATCHED");
        task.setDispatchedAt(LocalDateTime.now().minusMinutes(10));
        tasks.saveAndFlush(task);
    }
}
