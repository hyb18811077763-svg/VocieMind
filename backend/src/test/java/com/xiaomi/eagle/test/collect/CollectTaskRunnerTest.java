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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 员工侧执行：重复投递不重复抓取，结果落一条待发送记录；
 * 执行记录以 taskId 唯一，作为幂等与接管的锚点。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.mq.collect.transport=rocketmq",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_runner;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectTaskRunnerTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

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
    }

    @Test
    void duplicateDeliveryRunsOnceAndKeepsSingleResultRecord() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        when(collector.collect(anyString(), anyInt(), anyInt())).thenReturn(new CollectedResult(
                "1001", "样本", "{}",
                List.of(new CollectResultMessage.ResultComment("c1", "不错", "2026-11-20 10:00:00", 5)), 1, false));

        // Broker 不可用：结果必须留在待发送记录里，不能因为发不出去就丢
        org.mockito.Mockito.doThrow(new RuntimeException("broker down"))
                .when(gateway).send(anyString(), anyString(), anyString());

        CollectTaskMessage msg = new CollectTaskMessage(CollectContracts.SCHEMA_VERSION, "evt-1", batchId,
                task.getId(), "COMMENT", "demo", TARGET, 20, null, null, "样本", "2026-11-24T18:00:00");

        runner.handle(msg);
        runner.handle(msg);

        verify(collector, times(1)).collect(anyString(), anyInt(), anyInt());
        assertEquals(1, executions.findAll().size());
        assertEquals("COMPLETED", executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow().getStatus());
        // 只落了一条结果记录（Broker 未连通时留在待发送）
        assertEquals(1, resultOutbox.findAll().size());
        assertEquals("PENDING", resultOutbox.findAll().get(0).getStatus());
    }

    @Test
    void successfulGatherDispatchesResultAndMarksExecutionCompleted() throws Exception {
        Long batchId = submit();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        when(collector.collect(anyString(), anyInt(), anyInt())).thenReturn(new CollectedResult(
                "1001", "样本", "{}", List.of(), 1, false));
        doNothing().when(gateway).send(anyString(), anyString(), anyString());

        runner.handle(new CollectTaskMessage(CollectContracts.SCHEMA_VERSION, "evt-2", batchId, task.getId(),
                "COMMENT", "demo", TARGET, 20, null, null, "样本", "2026-11-24T18:00:00"));

        CollectExecution execution = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).orElseThrow();
        assertEquals("COMPLETED", execution.getStatus());
        assertEquals("SENT", resultOutbox.findAll().get(0).getStatus());
        verify(gateway, times(1)).send(anyString(), anyString(), any());
    }

    /** 商品任务只提交商品记录，避免与同批评论任务重复归档。 */
    @Test
    void productTaskDoesNotPublishComments() throws Exception {
        Long batchId = batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "双类型用例",
                List.of(new CollectBatchDtos.SubmitTask("product", "PRODUCT", "demo", TARGET, 2, null, "A", null))))
                .batchId();
        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        when(collector.collect(anyString(), anyInt(), anyInt())).thenReturn(new CollectedResult(
                "1001", "样本", "{}", List.of(new CollectResultMessage.ResultComment(
                "c1", "好用", "2026-11-25T10:00:00", 5)), 1, false));
        runner.handle(new CollectTaskMessage(CollectContracts.SCHEMA_VERSION, "product-event", batchId,
                task.getId(), "PRODUCT", "demo", TARGET, 2, null, null, "样本", "2026-11-25T10:00:00"));
        var payload = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(resultOutbox.findAll().get(0).getMessage());
        assertEquals(0, payload.path("comments").size());
        assertEquals("1001", payload.path("product").path("sourceProductId").asText());
    }

    private Long submit() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "员工执行用例",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null))))
                .batchId();
    }
}
