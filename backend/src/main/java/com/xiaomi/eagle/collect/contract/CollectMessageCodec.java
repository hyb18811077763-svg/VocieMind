package com.xiaomi.eagle.collect.contract;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.xiaomi.eagle.common.BusinessException;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 消息编解码 + 契约校验。
 *
 * <p>单独持有一个 ObjectMapper，不复用 MVC 的（MVC 那份把 Long 序列化成字符串，
 * 而消息契约要求 batchId / taskId 是 JSON 数字，两者不能混）。
 */
@Component
public class CollectMessageCodec {

    private final ObjectMapper mapper;

    public CollectMessageCodec() {
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /** 序列化；失败属于编码缺陷，直接抛业务异常让调用方看得见。 */
    public String encode(Object message) {
        try {
            return mapper.writeValueAsString(message);
        } catch (Exception e) {
            throw new BusinessException(500, "采集消息序列化失败: " + e.getMessage());
        }
    }

    /** 解析任务消息，必填字段缺失即拒绝，不做默认值猜测。 */
    public CollectTaskMessage decodeTask(String json) {
        CollectTaskMessage m;
        try {
            m = mapper.readValue(json, CollectTaskMessage.class);
        } catch (Exception e) {
            throw contract("任务消息不是合法 JSON: " + e.getMessage());
        }
        require(m != null, "任务消息为空");
        require(m.schemaVersion() == CollectContracts.SCHEMA_VERSION, "任务消息契约版本不支持: " + m.schemaVersion());
        require(text(m.eventId()), "任务消息缺少 eventId");
        require(m.batchId() > 0 && m.taskId() > 0, "任务消息缺少 batchId / taskId");
        require(text(m.taskType()), "任务消息缺少 taskType");
        require(text(m.source()), "任务消息缺少 source");
        require(text(m.target()), "任务消息缺少 target");
        require(m.maxItems() > 0, "任务消息缺少 maxItems");
        return m;
    }

    /** 解析结果消息。 */
    public CollectResultMessage decodeResult(String json) {
        CollectResultMessage m;
        try {
            m = mapper.readValue(json, CollectResultMessage.class);
        } catch (Exception e) {
            throw contract("结果消息不是合法 JSON: " + e.getMessage());
        }
        require(m != null, "结果消息为空");
        require(m.schemaVersion() == CollectContracts.SCHEMA_VERSION, "结果消息契约版本不支持: " + m.schemaVersion());
        require(text(m.eventId()), "结果消息缺少 eventId");
        require(m.batchId() > 0 && m.taskId() > 0, "结果消息缺少 batchId / taskId");
        require(text(m.status()), "结果消息缺少 status");
        require(text(m.collectedAt()), "结果消息缺少 collectedAt");
        require(text(m.resultKey()), "结果消息缺少 resultKey");
        require(m.chunkIndex() >= 1 && m.chunkTotal() >= m.chunkIndex(), "结果消息分片号非法");
        List<CollectResultMessage.ResultComment> comments = m.comments();
        require(comments != null, "结果消息缺少 comments 数组（可为空数组）");
        if (CollectContracts.TASK_FAILED.equals(m.status())) {
            require(m.failure() != null && text(m.failure().message()), "失败结果必须附结构化原因");
        }
        return m;
    }

    private static boolean text(String s) {
        return s != null && !s.isBlank();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw contract(message);
        }
    }

    private static BusinessException contract(String message) {
        // 422：消息不符合契约，重投也不会变好，消费方应当记录并跳过
        return new BusinessException(422, message);
    }
}
