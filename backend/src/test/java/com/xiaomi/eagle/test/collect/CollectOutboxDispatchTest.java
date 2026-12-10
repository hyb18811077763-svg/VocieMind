package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectBatch;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutbox;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxDispatcher;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectRocketGateway;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import org.apache.rocketmq.client.producer.SendResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * 任务二验收（老板侧）：Broker 短时中断 → 消息留 Outbox；恢复后补发成功；
 * 重试耗尽 → 任务与批次收敛为最终失败，原因可追踪。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.mq.collect.transport=rocketmq",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.outbox.max-attempts=2",
        "eagle.collect.v3.outbox.batch-size=20",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_outbox;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectOutboxDispatchTest {

    private static final String TARGET = "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001";

    @Autowired
    private CollectBatchService batchService;
    @Autowired
    private CollectOutboxDispatcher dispatcher;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @MockitoBean
    private CollectRocketGateway gateway;

    @BeforeEach
    void clean() {
        reset(gateway);
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
    }

    @Test
    void brokerDownKeepsEventAndRecoversOnLaterRound() throws Exception {
        Long batchId = submitOne();
        doThrow(new RuntimeException("broker 不可用")).when(gateway)
                .send(anyString(), anyString(), anyString());

        assertEquals(0, dispatcher.dispatchOnce());

        CollectOutbox row = outbox.findAll().get(0);
        assertEquals("PENDING", row.getStatus(), "Broker 挂了，事件必须留着等补发");
        assertEquals(1, row.getAttempts());
        assertEquals(1, row.getNextAttemptAt() == null ? 0 : 1, "退避时间应已写入");

        // 模拟退避时间到 + Broker 恢复
        rewind(row);
        doNothing().when(gateway).send(anyString(), anyString(), anyString());
        assertEquals(1, dispatcher.dispatchOnce());

        CollectOutbox sent = outbox.findAll().get(0);
        assertEquals("SENT", sent.getStatus());
        assertEquals("DISPATCHED", tasks.findByBatchIdOrderByIdAsc(batchId).get(0).getStatus());
        assertEquals(1, sent.getAttempts(), "attempts 记录失败次数，发送成功后保留作为证据");
    }

    @Test
    void exhaustRetriesConvergeTaskAndBatchToFailed() throws Exception {
        Long batchId = submitOne();
        doThrow(new RuntimeException("broker 长期不可用")).when(gateway)
                .send(anyString(), anyString(), anyString());

        dispatcher.dispatchOnce();
        CollectOutbox row = outbox.findAll().get(0);
        rewind(row);
        dispatcher.dispatchOnce();

        CollectOutbox dead = outbox.findAll().get(0);
        assertEquals("FAILED", dead.getStatus());
        assertEquals(2, dead.getAttempts());

        CollectTask task = tasks.findByBatchIdOrderByIdAsc(batchId).get(0);
        assertEquals("FAILED", task.getStatus());
        // 派发失败用 DISPATCH_FAILED：与老板侧对账的失败分类一致（派发/采集/结果投递/归档四类）
        assertEquals("DISPATCH_FAILED", task.getErrorCode());

        CollectBatch batch = batches.findById(batchId).orElseThrow();
        assertEquals("FAILED", batch.getStatus());
    }

    @Test
    void dependentTaskStaysPendingUntilPredecessorSucceeds() throws Exception {
        Long batchId = submitOneWithDependent();
        doNothing().when(gateway).send(anyString(), anyString(), anyString());
        dispatcher.dispatchOnce();

        List<CollectTask> children = tasks.findByBatchIdOrderByIdAsc(batchId);
        assertEquals(1, outbox.findAll().size(), "依赖任务不应在首批派发");
        assertEquals("PENDING", children.get(1).getStatus());
    }

    private Long submitOne() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "单任务",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null))))
                .batchId();
    }

    private Long submitOneWithDependent() {
        return batchService.submit(new CollectBatchDtos.SubmitBatchRequest("MANUAL", "带依赖",
                List.of(new CollectBatchDtos.SubmitTask("a", "COMMENT", "demo", TARGET, 20, null, "A", null),
                        new CollectBatchDtos.SubmitTask("b", "COMMENT", "demo", TARGET, 20, null, "B", "a"))))
                .batchId();
    }

    private void rewind(CollectOutbox row) {
        CollectOutbox fresh = outbox.findById(row.getId()).orElseThrow();
        fresh.setNextAttemptAt(LocalDateTime.now().minusSeconds(1));
        outbox.saveAndFlush(fresh);
    }
}
