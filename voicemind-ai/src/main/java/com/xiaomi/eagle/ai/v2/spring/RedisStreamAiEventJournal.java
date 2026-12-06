package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.InMemoryAiEventJournal;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 基于 Redis Stream (vm:ai:stream:{requestId}) 的跨实例 SSE 事件日志，支持 Last-Event-ID 断线重放。
 * 当 Redis 未启用时透明委派 {@link InMemoryAiEventJournal}。
 */
@Slf4j
public class RedisStreamAiEventJournal implements AiEventJournal {

    private static final String STREAM_PREFIX = "vm:ai:stream:";
    private static final String TERM_PREFIX = "vm:ai:term:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper mapper;
    private final long streamTtlSeconds;
    private final InMemoryAiEventJournal local = new InMemoryAiEventJournal();

    public RedisStreamAiEventJournal(StringRedisTemplate redisTemplate,
                                     ObjectMapper mapper,
                                     long streamTtlSeconds) {
        this.redisTemplate = redisTemplate;
        this.mapper = mapper;
        this.streamTtlSeconds = Math.max(60L, streamTtlSeconds);
    }

    @Override
    public long append(String requestId, String sessionId, String event, Map<String, Object> data) {
        long seq = local.append(requestId, sessionId, event, data);
        writeToRedis(requestId, sessionId, event, seq, data);
        return seq;
    }

    @Override
    public long appendTerminal(String requestId, String sessionId, String event, Map<String, Object> data) {
        if (redisTemplate == null) {
            return local.appendTerminal(requestId, sessionId, event, data);
        }
        String termKey = TERM_PREFIX + requestId;
        Boolean won = redisTemplate.opsForValue().setIfAbsent(termKey, event, Duration.ofSeconds(streamTtlSeconds));
        if (Boolean.FALSE.equals(won)) {
            Optional<AiV2Models.EventView> last = last(requestId);
            return last.map(AiV2Models.EventView::seq).orElse(0L);
        }
        long seq = local.appendTerminal(requestId, sessionId, event, data);
        writeToRedis(requestId, sessionId, event, seq, data);
        return seq;
    }

    @Override
    public List<AiV2Models.EventView> after(String requestId, long seq) {
        if (redisTemplate == null) {
            return local.after(requestId, seq);
        }
        List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream()
                .range(STREAM_PREFIX + requestId, Range.unbounded());
        if (records == null || records.isEmpty()) {
            return local.after(requestId, seq);
        }
        List<AiV2Models.EventView> list = new ArrayList<>();
        for (MapRecord<String, Object, Object> rec : records) {
            AiV2Models.EventView ev = toEventView(requestId, rec.getValue());
            if (ev != null && ev.seq() > seq) {
                list.add(ev);
            }
        }
        return list;
    }

    @Override
    public Optional<AiV2Models.EventView> last(String requestId) {
        if (redisTemplate == null) {
            return local.last(requestId);
        }
        List<AiV2Models.EventView> all = after(requestId, 0L);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    @Override
    public boolean terminal(String requestId) {
        if (redisTemplate == null) {
            return local.terminal(requestId);
        }
        return local.terminal(requestId) || Boolean.TRUE.equals(redisTemplate.hasKey(TERM_PREFIX + requestId));
    }

    @Override
    public void subscribe(String requestId, long afterSeq, Consumer<AiV2Models.EventView> listener) {
        if (redisTemplate == null) {
            local.subscribe(requestId, afterSeq, listener);
            return;
        }
        List<AiV2Models.EventView> missed = after(requestId, afterSeq);
        long maxDelivered = afterSeq;
        for (AiV2Models.EventView ev : missed) {
            try {
                listener.accept(ev);
            } catch (Exception ignored) {
            }
            maxDelivered = Math.max(maxDelivered, ev.seq());
        }
        local.subscribe(requestId, maxDelivered, listener);
    }

    @Override
    public void unsubscribe(String requestId, Consumer<AiV2Models.EventView> listener) {
        local.unsubscribe(requestId, listener);
    }

    @Override
    public void close(String requestId) {
        local.close(requestId);
    }

    private void writeToRedis(String requestId, String sessionId, String event, long seq, Map<String, Object> data) {
        if (redisTemplate == null) {
            return;
        }
        try {
            String streamKey = STREAM_PREFIX + requestId;
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("seq", String.valueOf(seq));
            fields.put("sessionId", sessionId == null ? "" : sessionId);
            fields.put("event", event == null ? "message" : event);
            fields.put("ts", String.valueOf(System.currentTimeMillis()));
            fields.put("data", mapper.writeValueAsString(data == null ? Map.of() : data));
            redisTemplate.opsForStream().add(streamKey, fields);
            redisTemplate.expire(streamKey, Duration.ofSeconds(streamTtlSeconds));
        } catch (Exception e) {
            log.warn("Redis Stream append warning requestId={}: {}", requestId, e.getMessage());
        }
    }

    private AiV2Models.EventView toEventView(String requestId, Map<Object, Object> raw) {
        try {
            long seq = Long.parseLong(String.valueOf(raw.getOrDefault("seq", "0")));
            String sessionId = String.valueOf(raw.getOrDefault("sessionId", ""));
            String event = String.valueOf(raw.getOrDefault("event", "message"));
            long ts = Long.parseLong(String.valueOf(raw.getOrDefault("ts", String.valueOf(System.currentTimeMillis()))));
            String dataJson = String.valueOf(raw.getOrDefault("data", "{}"));
            Map<String, Object> data = mapper.readValue(dataJson, new TypeReference<>() {});
            return new AiV2Models.EventView(seq, event, requestId, sessionId, data, ts);
        } catch (Exception e) {
            return null;
        }
    }
}
