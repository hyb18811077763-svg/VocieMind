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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 跨副本 SSE 事件日志（Redis Stream）。
 *
 * <p>写入端：seq 由 Redis INCR 原子分配，事件写入 {@code vm:ai:stream:{requestId}}，
 * 任一副本写的事件都按同一 seq 序列对外。终态用 {@code SETNX vm:ai:term:{requestId}} 去重。
 *
 * <p>读取端：{@link #subscribe} 不再挂进程内监听，而是按游标从同一 Redis Stream 持续轮询，
 * 因此「写入在副本 A、连接在副本 B」时 B 也能收到新事件；回放与实时读取共用同一个游标，
 * 客户端仍按对外 seq 去重。
 *
 * <p>Redis 不可用时：写路径降级到进程内日志，读路径回退进程内事件；MySQL 终态仍是权威，
 * 订阅端在事件缺失时由 {@code AiRequestSseSupport} 用状态快照补终态。
 */
@Slf4j
public class RedisStreamAiEventJournal implements AiEventJournal {

    private static final String STREAM_PREFIX = "vm:ai:stream:";
    private static final String TERM_PREFIX = "vm:ai:term:";
    private static final String SEQ_PREFIX = "vm:ai:seq:";
    private static final long POLL_INTERVAL_MS = 300L;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper mapper;
    private final long streamTtlSeconds;
    private final InMemoryAiEventJournal local = new InMemoryAiEventJournal();
    private final Set<String> localTerminal = ConcurrentHashMap.newKeySet();
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ai-sse-stream-poller");
        t.setDaemon(true);
        return t;
    });

    public RedisStreamAiEventJournal(StringRedisTemplate redisTemplate,
                                     ObjectMapper mapper,
                                     long streamTtlSeconds) {
        this.redisTemplate = redisTemplate;
        this.mapper = mapper;
        this.streamTtlSeconds = Math.max(60L, streamTtlSeconds);
        this.poller.scheduleWithFixedDelay(this::pollSubscriptions,
                POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public long append(String requestId, String sessionId, String event, Map<String, Object> data) {
        if (redisTemplate == null) {
            return local.append(requestId, sessionId, event, data);
        }
        try {
            long seq = nextSeq(requestId);
            writeToRedis(requestId, sessionId, event, seq, data);
            return seq;
        } catch (RuntimeException e) {
            log.warn("Redis Stream append fallback requestId={} reason={}", requestId, e.getMessage());
            return local.append(requestId, sessionId, event, data);
        }
    }

    @Override
    public long appendTerminal(String requestId, String sessionId, String event, Map<String, Object> data) {
        if (redisTemplate == null) {
            return local.appendTerminal(requestId, sessionId, event, data);
        }
        String termKey = TERM_PREFIX + requestId;
        try {
            Boolean won = redisTemplate.opsForValue().setIfAbsent(termKey, event,
                    Duration.ofSeconds(streamTtlSeconds));
            if (Boolean.FALSE.equals(won)) {
                return last(requestId).map(AiV2Models.EventView::seq).orElse(0L);
            }
        } catch (RuntimeException e) {
            log.warn("Redis Stream terminal claim fallback requestId={} reason={}", requestId, e.getMessage());
            return local.appendTerminal(requestId, sessionId, event, data);
        }
        localTerminal.add(requestId);
        long seq = append(requestId, sessionId, event, data);
        return seq;
    }

    @Override
    public List<AiV2Models.EventView> after(String requestId, long seq) {
        if (redisTemplate == null) {
            return local.after(requestId, seq);
        }
        try {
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
        } catch (RuntimeException e) {
            log.warn("Redis Stream read fallback requestId={} reason={}", requestId, e.getMessage());
            return local.after(requestId, seq);
        }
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
        if (localTerminal.contains(requestId)) {
            return true;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(TERM_PREFIX + requestId));
        } catch (RuntimeException e) {
            return local.terminal(requestId);
        }
    }

    @Override
    public void subscribe(String requestId, long afterSeq, Consumer<AiV2Models.EventView> listener) {
        if (listener == null) {
            return;
        }
        if (redisTemplate == null) {
            local.subscribe(requestId, afterSeq, listener);
            return;
        }
        Subscription sub = new Subscription(requestId, afterSeq, listener);
        subscriptions.put(requestId + "|" + System.identityHashCode(listener), sub);
        // 立即补发已落 Redis 的事件，之后由轮询器持续读取新事件（含其他副本写入）。
        flush(sub);
    }

    @Override
    public void unsubscribe(String requestId, Consumer<AiV2Models.EventView> listener) {
        if (redisTemplate == null) {
            local.unsubscribe(requestId, listener);
            return;
        }
        String key = requestId + "|" + System.identityHashCode(listener);
        subscriptions.remove(key);
    }

    @Override
    public void close(String requestId) {
        subscriptions.entrySet().removeIf(e -> e.getValue().requestId.equals(requestId));
        localTerminal.remove(requestId);
        local.close(requestId);
    }

    private void pollSubscriptions() {
        if (subscriptions.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Subscription> entry : subscriptions.entrySet()) {
            Subscription sub = entry.getValue();
            try {
                flush(sub);
            } catch (RuntimeException e) {
                log.debug("ai.sse poll error requestId={} reason={}", sub.requestId, e.getMessage());
            }
            if (sub.done) {
                subscriptions.remove(entry.getKey());
            }
        }
    }

    /**
     * 按 Redis Stream 记录 ID 增量读取：首次从头回放，之后只读上次记录之后的部分，
     * 避免每个订阅每 300ms 全量扫描整条事件流。对外仍按事件 seq 游标去重。
     */
    private void flush(Subscription sub) {
        if (redisTemplate == null) {
            for (AiV2Models.EventView ev : local.after(sub.requestId, sub.cursor)) {
                deliver(sub, ev);
            }
            return;
        }
        try {
            Range<String> range = sub.lastRedisId == null
                    ? Range.unbounded()
                    : Range.rightUnbounded(Range.Bound.exclusive(sub.lastRedisId));
            List<MapRecord<String, Object, Object>> records =
                    redisTemplate.opsForStream().range(STREAM_PREFIX + sub.requestId, range);
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> rec : records) {
                sub.lastRedisId = rec.getId().getValue();
                AiV2Models.EventView ev = toEventView(sub.requestId, rec.getValue());
                if (ev != null) {
                    deliver(sub, ev);
                }
                if (sub.done) {
                    return;
                }
            }
        } catch (RuntimeException e) {
            log.debug("ai.sse incremental read fallback requestId={} reason={}", sub.requestId, e.getMessage());
            for (AiV2Models.EventView ev : local.after(sub.requestId, sub.cursor)) {
                deliver(sub, ev);
            }
        }
    }

    private void deliver(Subscription sub, AiV2Models.EventView ev) {
        if (ev.seq() <= sub.cursor || sub.done) {
            return;
        }
        try {
            sub.listener.accept(ev);
            sub.cursor = ev.seq();
        } catch (RuntimeException e) {
            log.debug("ai.sse listener error requestId={} reason={}", sub.requestId, e.getMessage());
        }
        if (ev.terminal()) {
            sub.done = true;
        }
    }

    private long nextSeq(String requestId) {
        String key = SEQ_PREFIX + requestId;
        Long seq = redisTemplate.opsForValue().increment(key);
        redisTemplate.expire(key, Duration.ofSeconds(streamTtlSeconds));
        return seq == null ? 1L : seq;
    }

    private void writeToRedis(String requestId, String sessionId, String event, long seq,
                              Map<String, Object> data) {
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
            fields.put("data", mapper.writeValueAsString(AiV2Models.eventPayload(event, data)));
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

    private static final class Subscription {
        private final String requestId;
        private final Consumer<AiV2Models.EventView> listener;
        private volatile long cursor;
        private volatile String lastRedisId;
        private volatile boolean done;

        private Subscription(String requestId, long afterSeq, Consumer<AiV2Models.EventView> listener) {
            this.requestId = requestId;
            this.cursor = afterSeq;
            this.listener = listener;
        }
    }
}
