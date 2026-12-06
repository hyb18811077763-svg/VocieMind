package com.xiaomi.eagle.contract.event;

import java.time.Instant;

/**
 * 全平台统一异步事件信封（符合 V2.1 事件契约规范）。
 */
public record EventEnvelope<T>(
        String eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        String traceId,
        String aggregateId,
        long aggregateVersion,
        T payload
) {
}
