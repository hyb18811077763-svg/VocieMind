package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectAuditLog;
import com.xiaomi.eagle.collect.caifeng.CollectAuditRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutbox;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxService;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRecoveryService;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.caifeng.CollectTerminalService;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.micrawler.CollectExecution;
import com.xiaomi.eagle.collect.micrawler.CollectExecutionRepository;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutbox;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutboxRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务恢复（可靠性轮 ②）：员工崩溃后任务还能继续。
 *
 * <p>员工只有在「结果落库」时才推进任何状态，进程被杀后执行记录永远停在 RUNNING，
 * 消息也已经确认消费掉——没有恢复入口就只能等截止时间判失败。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.reconcile-interval-ms=3600000",
        "eagle.collect.v3.employee.lease-seconds=30",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_recovery;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectTaskRecoveryTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

    @Autowired
    private CollectTaskRecoveryService recovery;
    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectTerminalService terminal;
    @Autowired
    private CollectOutboxService outboxService;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private CollectExecutionRepository executions;
    @Autowired
    private CollectResultOutboxRepository resultOutbox;
    @Autowired
    private CollectAuditRepository audit;

    @BeforeEach
    void clean() {
        resultOutbox.deleteAll();
        executions.deleteAll();
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        audit.deleteAll();
    }

    @Test
    void crashedExecutionIsRedispatchedExactlyOnce() {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        crashedExecution(task, batchId, 1);

        assertEquals(1, recovery.redispatchStaleExecutions(), "租约过期的执行记录必须被恢复");

        String expectedEvent = outboxService.stableEventId("redispatch:" + task.getId() + ":1");
        CollectOutbox event = outbox.findByEventId(expectedEvent).orElse(null);
        assertNotNull(event, "重新派发要写 Outbox，不是直接发消息");
        assertEquals(CollectContracts.TOPIC_TASK, event.getTopic());

        CollectTask after = tasks.findById(task.getId()).orElseThrow();
        assertEquals("DISPATCHED", after.getStatus());
        assertEquals(expectedEvent, after.getEventId());
        assertEquals(2, after.getAttempt(), "重派一次要能看出来");
        assertTrue(audit.findByTaskIdOrderByIdAsc(task.getId()).stream()
                        .anyMatch(a -> "TASK_REDISPATCHED".equals(a.getKind())),
                "恢复动作必须留痕，否则运维不知道任务被谁重派过");

        // 再扫一轮：同一代次已经补发过，不重复造事件、也不刷 attempt
        assertEquals(0, recovery.redispatchStaleExecutions());
        assertEquals(2, tasks.findById(task.getId()).orElseThrow().getAttempt());
        // 首批派发 1 条 + 重派 1 条；重派事件不能重复
        assertEquals(2, outbox.findAll().stream().filter(o -> task.getId().equals(o.getTaskId())).count());
        assertEquals(1, outbox.findAll().stream()
                .filter(o -> expectedEvent.equals(o.getEventId())).count());
    }

    @Test
    void liveLeaseIsNotRedispatched() {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        crashedExecution(task, batchId, 1);
        CollectExecution execution = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();
        execution.setLeaseUntil(LocalDateTime.now().plusMinutes(5));
        executions.saveAndFlush(execution);

        assertEquals(0, recovery.redispatchStaleExecutions(), "别人还在跑的时候不能抢");
        assertEquals(1, tasks.findById(task.getId()).orElseThrow().getAttempt());
    }

    @Test
    void taskWithStoredResultIsNotRedispatched() {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        crashedExecution(task, batchId, 1);

        CollectResultOutbox row = new CollectResultOutbox();
        row.setEventId("evt-result");
        row.setTaskId(task.getId());
        row.setBatchId(batchId);
        row.setTopic(CollectContracts.TOPIC_RESULT);
        row.setMessage("{}");
        row.setStatus("PENDING");
        row.setAttempts(0);
        row.setCreatedAt(LocalDateTime.now());
        row.setNextAttemptAt(LocalDateTime.now());
        resultOutbox.saveAndFlush(row);

        assertEquals(0, recovery.redispatchStaleExecutions(),
                "员工已经采集完、结果在投递链路上，重复采集只会制造两条不同载荷");
    }

    @Test
    void terminalTaskIsNotRedispatched() {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        crashedExecution(task, batchId, 1);
        terminal.finish(CollectTerminalService.Finish.failed(task.getId(),
                "COLLECT_FAILED", "员工执行失败", "test"));

        assertEquals(0, recovery.redispatchStaleExecutions(), "已终态的任务不能重派，否则就是造迟到结果");
    }

    @Test
    void unclaimedTaskIsRedispatchedAfterTwoLeases() {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        // 派出去很久、始终没有执行记录：员工侧没起来或消息丢了
        task.setDispatchedAt(LocalDateTime.now().minusMinutes(10));
        task.setStatus("DISPATCHED");
        tasks.saveAndFlush(task);

        assertEquals(1, recovery.redispatchUnclaimedTasks());
        assertEquals(2, tasks.findById(task.getId()).orElseThrow().getAttempt());
        String event = outboxService.stableEventId("redispatch:" + task.getId() + ":0");
        assertNotNull(outbox.findByEventId(event).orElse(null));

        assertEquals(0, recovery.redispatchUnclaimedTasks());
    }

    @Test
    void claimedTaskIsNotTouchedByUnclaimedScan() {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        // 有执行记录但还在租约内：归「执行租约」那条路径管，这里不能插手
        crashedExecution(task, batchId, 1);
        task.setDispatchedAt(LocalDateTime.now().minusMinutes(10));
        tasks.saveAndFlush(task);

        assertEquals(0, recovery.redispatchUnclaimedTasks());
    }

    // ------------------------------------------------------------------ 构造

    private Long submit() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "恢复用例",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null))))
                .batchId();
    }

    /** 员工领取后崩溃：执行记录停在 RUNNING，租约已过期，没有结果。 */
    private void crashedExecution(CollectTask task, Long batchId, int generation) {
        CollectExecution execution = new CollectExecution();
        execution.setTaskId(task.getId());
        execution.setBatchId(batchId);
        execution.setEventId(task.getEventId());
        execution.setStatus("RUNNING");
        execution.setAttempts(generation);
        execution.setGeneration(generation);
        execution.setResultKey("task-" + task.getId() + "-dead");
        execution.setStartedAt(LocalDateTime.now().minusMinutes(10));
        execution.setHeartbeatAt(LocalDateTime.now().minusMinutes(10));
        execution.setLeaseUntil(LocalDateTime.now().minusSeconds(5));
        executions.saveAndFlush(execution);
    }
}
