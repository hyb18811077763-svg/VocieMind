package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectReconcileService;
import com.xiaomi.eagle.collect.caifeng.CollectRocketGateway;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
import com.xiaomi.eagle.collect.micrawler.CollectExecution;
import com.xiaomi.eagle.collect.micrawler.CollectExecutionRepository;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutbox;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutboxRepository;
import com.xiaomi.eagle.collect.micrawler.CollectResultSink;
import com.xiaomi.eagle.collect.micrawler.CollectTaskRunner;
import com.xiaomi.eagle.collect.micrawler.CollectedResult;
import com.xiaomi.eagle.collect.micrawler.SourceCollector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务二验收（可靠性轮）：员工结果送不回来时，老板侧仍有最终状态。
 *
 * <p>覆盖：租约过期接管、旧执行者迟到提交被拒、结果 Topic 永久不可达按截止时间收敛、
 * 短暂故障恢复后只发布一次。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.mq.collect.transport=rocketmq",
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
        "spring.datasource.url=jdbc:h2:mem:collect_lease;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectEmployeeLeaseTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

    @Autowired
    private CollectTaskRunner runner;
    @Autowired
    private CollectResultSink sink;
    @Autowired
    private CollectReconcileService reconcileService;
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
    private CollectResultOutboxRepository resultOutbox;
    @MockitoBean
    private SourceCollector collector;
    @MockitoBean
    private CollectRocketGateway gateway;

    @BeforeEach
    void clean() {
        reset(collector, gateway);
        resultOutbox.deleteAll();
        executions.deleteAll();
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        when(collector.collect(anyString(), anyInt(), anyInt())).thenReturn(new CollectedResult(
                "1001", "样本", "{}",
                List.of(new CollectResultMessage.ResultComment("c1", "不错", "2026-11-20 10:00:00", 5)), 1, false));
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void expiredLeaseIsTakenOverWithNewGeneration() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        CollectTaskMessage msg = taskMessage(batchId, task.getId(), "evt-1");

        doThrow(new RuntimeException("broker down")).when(gateway).send(anyString(), anyString(), anyString());
        runner.handle(msg);
        CollectExecution first = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();
        assertEquals("COMPLETED", first.getStatus());
        assertEquals(1, first.getGeneration());

        // 员工崩溃后重启：执行记录回到 RUNNING、租约已过期，结果没送达
        first.setStatus("RUNNING");
        first.setHeartbeatAt(LocalDateTime.now().minusMinutes(5));
        first.setLeaseUntil(LocalDateTime.now().minusMinutes(5));
        first.setFinishedAt(null);
        executions.saveAndFlush(first);
        resultOutbox.deleteAll();

        doNothing().when(gateway).send(anyString(), anyString(), anyString());
        runner.handle(msg);

        CollectExecution taken = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();
        assertEquals("COMPLETED", taken.getStatus());
        assertEquals(2, taken.getGeneration(), "接管必须推进执行代次");
        assertEquals(1, resultOutbox.findAll().size(), "接管后只发布一份结果");
        assertEquals("SENT", resultOutbox.findAll().get(0).getStatus());
    }

    @Test
    void leaseNotExpiredIsNotTakenOver() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        CollectTaskMessage msg = taskMessage(batchId, task.getId(), "evt-1");

        doThrow(new RuntimeException("broker down")).when(gateway).send(anyString(), anyString(), anyString());
        runner.handle(msg);
        CollectExecution first = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();

        // 假装别的员工正在跑：租约还没到期
        first.setStatus("RUNNING");
        first.setFinishedAt(null);
        first.setGeneration(3);
        first.setLeaseUntil(LocalDateTime.now().plusMinutes(5));
        first.setHeartbeatAt(LocalDateTime.now());
        executions.saveAndFlush(first);
        resultOutbox.deleteAll();

        // 租约未到期：本次不能确认消费，否则这条任务就永久丢了
        assertFalse(runner.handle(msg), "租约未到期时必须让 MQ 重投，不能确认");

        CollectExecution after = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();
        assertEquals(3, after.getGeneration(), "租约未到期时不得接管");
        assertEquals("RUNNING", after.getStatus());
        verify(collector, times(1)).collect(anyString(), anyInt(), anyInt());
    }

    @Test
    void staleExecutorCannotOverwriteResultAfterTakeover() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);

        CollectExecution exec = new CollectExecution();
        exec.setTaskId(task.getId());
        exec.setBatchId(batchId);
        exec.setEventId("evt-1");
        exec.setStatus("RUNNING");
        exec.setAttempts(1);
        exec.setGeneration(1);
        exec.setResultKey("task-" + task.getId() + "-old");
        exec.setStartedAt(LocalDateTime.now().minusMinutes(5));
        exec.setHeartbeatAt(LocalDateTime.now().minusMinutes(5));
        exec.setLeaseUntil(LocalDateTime.now().minusMinutes(5));
        executions.saveAndFlush(exec);

        // 另一个消费者接管：代次推进到 2
        int taken = executions.takeover(exec.getId(), 1, "evt-2", LocalDateTime.now(),
                LocalDateTime.now().minusMinutes(1), LocalDateTime.now().plusMinutes(2));
        assertEquals(1, taken);

        // 旧执行者此时才提交：条件更新落空，结果不得入库
        boolean accepted = sink.submit(successMsg(batchId, task.getId(), "evt-old", "task-" + task.getId() + "-old"),
                exec, CollectContracts.TASK_SUCCESS, null, "迟到提交");
        assertFalse(accepted, "旧代次的提交必须被拒绝");
        assertEquals(0, resultOutbox.findAll().size());

        CollectExecution current = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();
        assertEquals("RUNNING", current.getStatus(), "接管者的执行权不能被迟到提交覆盖");
        assertEquals(2, current.getGeneration());

        // 接管者提交：通过
        boolean acceptedByOwner = sink.submit(
                successMsg(batchId, task.getId(), "evt-new", "task-" + task.getId() + "-new"),
                current, CollectContracts.TASK_SUCCESS, null, "接管者提交");
        assertTrue(acceptedByOwner);
        assertEquals(1, resultOutbox.findAll().size());
        assertNotEquals(0L, resultOutbox.findAll().get(0).getId());
    }

    @Test
    void undeliverableResultConvergesTaskAndBatchAtDeadline() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);

        // 结果正文还在，但发送已耗尽（Broker 长期不可用）
        CollectResultOutbox failed = new CollectResultOutbox();
        failed.setEventId("evt-dead");
        failed.setTaskId(task.getId());
        failed.setBatchId(batchId);
        failed.setTopic(CollectContracts.TOPIC_RESULT);
        failed.setMessage("{\"status\":\"SUCCESS\"}");
        failed.setStatus("FAILED");
        failed.setAttempts(5);
        failed.setResultStatus("SUCCESS");
        failed.setFailureClass("RESULT_DELIVERY_FAILED");
        failed.setLastError("RemotingConnectException: broker down");
        failed.setCreatedAt(LocalDateTime.now());
        failed.setNextAttemptAt(LocalDateTime.now());
        resultOutbox.saveAndFlush(failed);

        // 任务早已超过截止时间
        task.setCreatedAt(LocalDateTime.now().minusMinutes(30));
        tasks.saveAndFlush(task);

        assertEquals(1, reconcileService.convergeExpiredTasks(), "到期对账应收敛该任务");

        CollectTask converged = tasks.findById(task.getId()).orElseThrow();
        assertEquals("FAILED", converged.getStatus());
        assertEquals("RESULT_DELIVERY_FAILED", converged.getErrorCode(), "分类要能指出是结果投递失败");
        assertEquals("FAILED", batches.findById(batchId).orElseThrow().getStatus(),
                "批次不能永久 RUNNING");
        assertEquals(5, resultOutbox.findAll().get(0).getAttempts(), "重试次数与失败分类要保留");
    }

    @Test
    void temporaryBrokerFailureIsRetriedAndPublishedOnce() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        CollectTaskMessage msg = taskMessage(batchId, task.getId(), "evt-1");

        doThrow(new RuntimeException("broker down")).when(gateway).send(anyString(), anyString(), anyString());
        runner.handle(msg);
        List<CollectResultOutbox> rows = resultOutbox.findAll();
        assertEquals(1, rows.size(), "发不出去也必须留在库里");
        assertEquals("PENDING", rows.get(0).getStatus());
        assertEquals("COMPLETED", executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow().getStatus(),
                "员工采集完成是既成事实");

        // Broker 恢复：补发成功且只有一条
        doNothing().when(gateway).send(anyString(), anyString(), anyString());
        rows.get(0).setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        resultOutbox.saveAndFlush(rows.get(0));
        assertTrue(sink.trySend(resultOutbox.findById(rows.get(0).getId()).orElseThrow()));

        assertEquals(1, resultOutbox.findAll().size());
        assertEquals("SENT", resultOutbox.findAll().get(0).getStatus());
        verify(gateway, times(2)).send(anyString(), anyString(), any());
    }

    // ------------------------------------------------------------------ 构造

    private Long submit() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "员工租约用例",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null))))
                .batchId();
    }

    private CollectTaskMessage taskMessage(Long batchId, Long taskId, String eventId) {
        return new CollectTaskMessage(CollectContracts.SCHEMA_VERSION, eventId, batchId, taskId,
                "COMMENT", "demo", TARGET, 20, null, null, "样本", "2026-11-24T18:00:00");
    }

    private CollectResultMessage successMsg(Long batchId, Long taskId, String eventId, String resultKey) {
        return new CollectResultMessage(CollectContracts.SCHEMA_VERSION, eventId, batchId, taskId,
                CollectContracts.TASK_SUCCESS, "2026-11-24T18:00:00+08:00", resultKey, 1, 1, "HTTP",
                new CollectResultMessage.ResultProduct("1001", "样本", "{}"),
                List.of(new CollectResultMessage.ResultComment("c1", "不错", "2026-11-20 10:00:00", 5)),
                null, null);
    }
}
