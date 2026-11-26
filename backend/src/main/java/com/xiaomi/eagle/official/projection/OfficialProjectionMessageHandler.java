package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消费侧业务入口（不含任何 RocketMQ 类型，便于离线单测）。
 *
 * <p>两步：<b>有界合并</b>（同一 commentKey 的多条通知只保留版本最高的一条，
 * 再去重成 officialKey 列表）→ <b>投影</b> → <b>ACK 判定</b>。
 *
 * <p>ACK 规则只有一条：{@code report.allSettled()}。也就是"每一条都已经写进 ES，
 * 或者义务已记录在 Mongo（退避/FAILED/隔离/别人持有租约）"。任何"两头空"都必须重投。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialProjectionMessageHandler {

    private final OfficialProjectionProperties properties;
    private final OfficialProjectCodec codec;
    private final OfficialIndexProjector projector;

    public OfficialProjectionMessageHandler(OfficialProjectionProperties properties,
                                            OfficialProjectCodec codec, OfficialIndexProjector projector) {
        this.properties = properties;
        this.codec = codec;
        this.projector = projector;
    }

    /** 消费端真实入口：原始消息体（可能含契约不合法的毒丸）。 */
    public Result handleBodies(List<String> bodies) {
        List<OfficialProjectMessage> decoded = new ArrayList<>();
        int invalid = 0;
        for (String body : bodies) {
            try {
                decoded.add(codec.decode(body));
            } catch (BusinessException e) {
                // 契约错误重投不会变好：记 error 后跳过，避免毒丸拖死队列
                invalid++;
                log.error("official 通知不符合契约，跳过: {}", e.getMessage());
            }
        }
        Result result = handle(decoded);
        return new Result(result.ack(), bodies.size(), result.merged(), result.invalid() + invalid,
                result.report());
    }

    public Result handle(List<OfficialProjectMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return new Result(true, 0, 0, 0, null);
        }
        Map<String, OfficialProjectMessage> newest = new LinkedHashMap<>();
        int invalid = 0;
        for (OfficialProjectMessage message : messages) {
            if (message == null || message.officialKey() == null || message.officialKey().isBlank()) {
                invalid++;
                continue;
            }
            OfficialProjectMessage current = newest.get(message.officialKey());
            if (current == null || current.version() <= message.version()) {
                newest.put(message.officialKey(), message);
            }
        }
        int merged = messages.size() - newest.size() - invalid;
        List<String> keys = newest.values().stream()
                .map(OfficialProjectMessage::officialKey)
                .distinct()
                .limit(Math.max(1, properties.getMergeMaxKeys()))
                .toList();
        OfficialProjectionReport report = projector.projectKeys(keys);
        boolean ack = report.allSettled();
        if (!ack) {
            log.warn("official 投影有未落定的条目，禁止 ACK claim={} items={}", report.claimId(),
                    report.items().size());
        }
        return new Result(ack, messages.size(), merged, invalid, report);
    }

    /** ack=false ⇒ 消费端必须 RECONSUME_LATER。 */
    public record Result(boolean ack, int received, int merged, int invalid,
                         OfficialProjectionReport report) {
    }
}
