package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectBatch;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * 任务一验收：提交两任务 → 一个批次两条子任务 + 首批事件；
 * 无效目标、循环依赖在建批次前拒绝；事务回滚时三类记录都不留。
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
        "spring.datasource.url=jdbc:h2:mem:collect_batch;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectBatchSubmitTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectTaskRepository tasks;
    @MockitoSpyBean
    private CollectOutboxRepository outbox;

    @AfterEach
    void clean() {
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
    }

    @Test
    void submitCreatesOneBatchTwoTasksAndOnlyFirstWaveEvent() {
        CollectBatchDtos.SubmitBatchResponse response = batchService.submit(request(
                new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "商品A", null),
                new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "商品B", "a")));

        assertNotNull(response.batchId());
        assertTrue(response.batchNo().startsWith("CB"));

        CollectBatch batch = batches.findById(response.batchId()).orElseThrow();
        assertEquals("PENDING", batch.getStatus());
        assertEquals(2, batch.getTotalTasks());

        List<CollectTask> children = tasks.findByBatchIdOrderByIdAsc(response.batchId());
        assertEquals(2, children.size());
        CollectTask first = children.get(0);
        CollectTask second = children.get(1);
        // 首批任务一进 Outbox 就算「已投递」（发送由 Outbox 保证，不必等 Broker 回执）
        assertEquals("DISPATCHED", first.getStatus());
        assertNotNull(first.getEventId());
        assertEquals("PENDING", second.getStatus());
        // 依赖任务此时不派发，只有首批一个事件
        assertEquals(first.getId(), second.getDependsOnTaskId());
        assertEquals(1, outbox.findAll().size());
        assertEquals(first.getId(), outbox.findAll().get(0).getTaskId());
        assertEquals("PENDING", outbox.findAll().get(0).getStatus());
    }

    @Test
    void targetOutsideSourceBaseUrlIsRejectedBeforeAnyWrite() {
        BusinessException e = assertThrows(BusinessException.class, () -> batchService.submit(request(
                new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo",
                        "http://127.0.0.1:8080/evil/reviews?sku=1", 20, null, "商品A", null))));
        assertTrue(e.getMessage().contains("受控") || e.getMessage().contains("前缀"), e.getMessage());
        assertEquals(0, batches.count());
        assertEquals(0, tasks.count());
        assertEquals(0, outbox.count());
    }

    @Test
    void unknownSourceIsRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> batchService.submit(request(
                new CollectBatchDtos.SubmitTask("a", "COMMENT", "taobao", TARGET, 20, null, "商品A", null))));
        assertTrue(e.getMessage().contains("未登记") || e.getMessage().contains("来源"), e.getMessage());
        assertEquals(0, batches.count());
    }

    @Test
    void cyclicDependencyIsRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> batchService.submit(request(
                new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", "b"),
                new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", "a"))));
        assertTrue(e.getMessage().contains("循环") || e.getMessage().contains("依赖"), e.getMessage());
        assertEquals(0, batches.count());
    }

    @Test
    void maxItemsAboveLimitIsRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> batchService.submit(request(
                new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 9999, null, "A", null))));
        assertTrue(e.getMessage().contains("1..200"), e.getMessage());
    }

    @Test
    void rollbackOnOutboxFailureLeavesNoBatchTaskOrEvent() {
        doThrow(new IllegalStateException("模拟写 Outbox 失败")).when(outbox).save(any());
        assertThrows(IllegalStateException.class, () -> batchService.submit(request(
                new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null),
                new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", null))));

        assertEquals(0, batches.count());
        assertEquals(0, tasks.count());
        assertEquals(0, outbox.count());
        assertNull(outbox.findAll().stream().findFirst().orElse(null));
    }

    private CollectBatchDtos.SubmitBatchRequest request(CollectBatchDtos.SubmitTask... items) {
        return new CollectBatchDtos.SubmitBatchRequest("MANUAL", "验收用例", List.of(items));
    }
}
