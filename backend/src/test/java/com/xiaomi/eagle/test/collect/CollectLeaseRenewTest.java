package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectRocketGateway;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
import com.xiaomi.eagle.collect.micrawler.CollectExecution;
import com.xiaomi.eagle.collect.micrawler.CollectExecutionRepository;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutboxRepository;
import com.xiaomi.eagle.collect.micrawler.CollectTaskRunner;
import com.xiaomi.eagle.collect.micrawler.CollectedResult;
import com.xiaomi.eagle.collect.micrawler.SourceCollector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * 任务三验收：租约续期与所有权丢失。
 *
 * <p>租约设 5 秒、续期间隔 1 秒，让「采集比租约长」这件事在测试里真实发生：
 * 采集 8 秒仍能正常完成，说明续租确实在跑；把续租改成失败后，员工不再提交结果，
 * 说明丢失所有权后不会产出「有效」结果。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.mq.collect.transport=rocketmq",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.lease-seconds=5",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.scheduler-enabled=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_lease_renew;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectLeaseRenewTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=9401";

    @Autowired
    private CollectTaskRunner runner;
    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private CollectResultOutboxRepository resultOutbox;
    @MockitoBean
    private SourceCollector collector;
    @MockitoBean
    private CollectRocketGateway gateway;
    @MockitoSpyBean
    private CollectExecutionRepository executions;

    @BeforeEach
    void clean() throws Exception {
        reset(collector, gateway, executions);
        resultOutbox.deleteAll();
        executions.deleteAll();
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        doNothing().when(gateway).send(anyString(), anyString(), anyString());
    }

    @Test
    void longCollectionKeepsLeaseAliveAndFinishes() throws Exception {
        CollectTask task = submit();
        when(collector.collect(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
            Thread.sleep(8_000);
            return new CollectedResult("9401", "长任务", "{}", List.of(
                    new CollectResultMessage.ResultComment("c1", "慢", "2026-11-23 10:00:00", 5)), 1, false);
        });

        LocalDateTime started = LocalDateTime.now();
        runner.handle(message(task));

        CollectExecution execution = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId())
                .orElseThrow();
        assertEquals("COMPLETED", execution.getStatus(), "采集超过租约也能跑完");
        assertTrue(execution.getLeaseUntil().isAfter(started.plusSeconds(6)),
                "租约被续到开始 6 秒之后，说明心跳确实在续：" + execution.getLeaseUntil());
        assertEquals(1, resultOutbox.findAll().size(), "结果照常提交");
    }

    @Test
    void lostOwnershipStopsSubmittingResults() throws Exception {

        CollectTask task = submit();
        // 续租拿不到行：说明别人已经接管
        doReturn(0).when(executions).renewLease(anyLong(), anyInt(), anyInt(), any(), any());
        when(collector.collect(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
            Thread.sleep(3_000);
            return new CollectedResult("9401", "丢失所有权", "{}", List.of(
                    new CollectResultMessage.ResultComment("c1", "x", "2026-11-23 10:00:00", 5)), 1, false);
        });

        runner.handle(message(task));

        assertEquals(0, resultOutbox.findAll().size(), "丢失所有权后不得提交结果");
        CollectExecution execution = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId())
                .orElseThrow();
        assertEquals("RUNNING", execution.getStatus(), "执行记录保持原状，交给接管的 generation");
        assertEquals("DISPATCHED", tasks.findById(task.getId()).orElseThrow().getStatus());
    }

    private CollectTask submit() {
        Long batchId = batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "续租用例",
                        List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null))))
                .batchId();
        return tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
    }

    private CollectTaskMessage message(CollectTask task) {
        return new CollectTaskMessage(CollectContracts.SCHEMA_VERSION, "evt-lease", task.getBatchId(),
                task.getId(), "COMMENT", "demo", TARGET, 20, null, null, "A", "2026-11-25T09:00:00");
    }
}
