package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
import com.xiaomi.eagle.common.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 任务 / 结果消息契约：必填字段缺失、版本不符、分片号非法都要被拒绝。 */
class CollectContractCodecTest {

    private final CollectMessageCodec codec = new CollectMessageCodec();

    @Test
    void taskMessageRoundTripKeepsNumericIdsAndExternalTarget() {
        CollectTaskMessage message = new CollectTaskMessage(CollectContracts.SCHEMA_VERSION, "evt-1", 12L, 34L,
                "COMMENT", "demo", "http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001", 30,
                null, 99L, "样本商品", "2026-11-24T18:00:00");

        String json = codec.encode(message);
        // 契约要求 batchId/taskId 是 JSON 数字，不能被 MVC 的 Long→String 序列化污染
        assertTrue(json.contains("\"batchId\":12"), json);
        assertTrue(json.contains("\"taskId\":34"), json);

        CollectTaskMessage back = codec.decodeTask(json);
        assertEquals(message, back);
        assertEquals("http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=1001", back.target());
    }

    @Test
    void taskMessageWithoutRequiredFieldIsRejected() {
        String json = "{\"schemaVersion\":3,\"eventId\":\"e\",\"batchId\":1,\"taskId\":2,"
                + "\"taskType\":\"COMMENT\",\"source\":\"demo\",\"target\":\"http://x\",\"maxItems\":0}";
        BusinessException e = assertThrows(BusinessException.class, () -> codec.decodeTask(json));
        assertEquals(422, e.getCode());
        assertTrue(e.getMessage().contains("maxItems"));
    }

    @Test
    void wrongSchemaVersionIsRejected() {
        String json = "{\"schemaVersion\":2,\"eventId\":\"e\",\"batchId\":1,\"taskId\":2,"
                + "\"taskType\":\"COMMENT\",\"source\":\"demo\",\"target\":\"http://x\",\"maxItems\":5}";
        assertThrows(BusinessException.class, () -> codec.decodeTask(json));
    }

    @Test
    void resultMessageRequiresFailureReasonWhenFailed() {
        CollectResultMessage failed = new CollectResultMessage(CollectContracts.SCHEMA_VERSION, "e", 1L, 2L,
                CollectContracts.TASK_FAILED, "2026-11-24T18:00:00+08:00", "task-2-abc", 1, 1,
                "HTTP", null, List.of(), null, null);
        String json = codec.encode(failed);
        BusinessException e = assertThrows(BusinessException.class, () -> codec.decodeResult(json));
        assertTrue(e.getMessage().contains("结构化原因"));
    }

    @Test
    void resultMessageAcceptsSuccessPayloadAndChunks() {
        CollectResultMessage ok = new CollectResultMessage(CollectContracts.SCHEMA_VERSION, "e", 1L, 2L,
                CollectContracts.TASK_SUCCESS, "2026-11-24T18:00:00+08:00", "task-2-abc", 2, 3,
                "HTTP",
                new CollectResultMessage.ResultProduct("1001", "样本", "{}"),
                List.of(new CollectResultMessage.ResultComment("demo-1001-1", "不错", "2026-11-20 10:00:00", 5)),
                null, null);
        CollectResultMessage back = codec.decodeResult(codec.encode(ok));
        assertEquals(2, back.chunkIndex());
        assertEquals(3, back.chunkTotal());
        assertEquals(1, back.comments().size());
        assertNull(back.failure());
    }

    @Test
    void illegalChunkIndexIsRejected() {
        CollectResultMessage bad = new CollectResultMessage(CollectContracts.SCHEMA_VERSION, "e", 1L, 2L,
                CollectContracts.TASK_SUCCESS, "2026-11-24T18:00:00+08:00", "k", 3, 2,
                "HTTP", null, List.of(), null, null);
        assertThrows(BusinessException.class, () -> codec.decodeResult(codec.encode(bad)));
    }
}
