package com.xiaomi.eagle.official.projection;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通知消息编解码。
 *
 * <p><b>必须用独立 ObjectMapper</b>：项目的 MVC mapper（{@code JacksonConfig}）把 Long 序列化成字符串，
 * 而消息契约里 {@code version} 是数字；用 MVC mapper 编码会让消费端 {@code readValue(long)} 失败。
 * 与 {@code CollectMessageCodec} 的既有做法一致。
 */
@Component
public class OfficialProjectCodec {

    private final ObjectMapper mapper;

    public OfficialProjectCodec() {
        this.mapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public String encode(OfficialProjectMessage message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("taskId", message.taskId());
        payload.put("officialKey", message.officialKey());
        payload.put("datasetKey", message.datasetKey());
        payload.put("version", message.version());
        payload.put("attempt", message.attempt());
        payload.put("claimId", message.claimId());
        payload.put("reason", message.reason());
        payload.put("notifiedAt", message.notifiedAt());
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new BusinessException(500, "通知消息编码失败: " + e.getMessage());
        }
    }

    public OfficialProjectMessage decode(String body) {
        if (body == null || body.isBlank()) {
            throw new BusinessException(422, "通知消息为空");
        }
        try {
            OfficialProjectMessage message = mapper.readValue(body, OfficialProjectMessage.class);
            if (message.taskId() == null || message.taskId().isBlank()) {
                throw new BusinessException(422, "通知消息缺 taskId");
            }
            if (message.officialKey() == null || message.officialKey().isBlank()) {
                throw new BusinessException(422, "通知消息缺 officialKey");
            }
            return message;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(422, "通知消息不符合契约: " + e.getMessage());
        }
    }
}
