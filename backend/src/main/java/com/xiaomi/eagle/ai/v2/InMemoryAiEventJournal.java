package com.xiaomi.eagle.ai.v2;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 内存事件日志：SSE 订阅 + 断线回放 + 序号去重。
 *
 * <p>只有这里分配 seq；模型上下文里的 seq 不参与对外事件（内核转发前会剥掉），
 * 否则两条序号序列会让前端去重逻辑失效。
 */
public class InMemoryAiEventJournal implements AiEventJournal {

    /** 单个请求最多保留的事件数：长任务也不允许无限吃内存。 */
    private static final int MAX_EVENTS = 512;

    private static final class Channel {
        private final List<AiV2Models.EventView> events = new ArrayList<>();
        private final List<Consumer<AiV2Models.EventView>> listeners = new CopyOnWriteArrayList<>();
        private long nextSeq = 1;
        private boolean terminal;
        private long terminalSeq;
    }

    private final Map<String, Channel> channels = new ConcurrentHashMap<>();

    @Override
    public long append(String requestId, String sessionId, String event, Map<String, Object> data) {
        Channel channel = channels.computeIfAbsent(requestId, key -> new Channel());
        AiV2Models.EventView view;
        List<Consumer<AiV2Models.EventView>> targets;
        synchronized (channel) {
            long seq = channel.nextSeq++;
            view = new AiV2Models.EventView(seq, event, requestId, sessionId,
                    AiV2Models.eventPayload(event, data), System.currentTimeMillis());
            channel.events.add(view);
            if (channel.events.size() > MAX_EVENTS) {
                channel.events.remove(0);
            }
            if (view.terminal()) {
                channel.terminal = true;
                channel.terminalSeq = seq;
            }
            targets = List.copyOf(channel.listeners);
        }
        for (Consumer<AiV2Models.EventView> listener : targets) {
            notifySafely(listener, view);
        }
        return view.seq();
    }

    @Override
    public long appendTerminal(String requestId, String sessionId, String event, Map<String, Object> data) {
        Channel channel = channels.computeIfAbsent(requestId, key -> new Channel());
        synchronized (channel) {
            if (channel.terminal) {
                return channel.terminalSeq;
            }
        }
        return append(requestId, sessionId, event, data);
    }

    @Override
    public List<AiV2Models.EventView> after(String requestId, long seq) {
        Channel channel = channels.get(requestId);
        if (channel == null) {
            return List.of();
        }
        synchronized (channel) {
            List<AiV2Models.EventView> out = new ArrayList<>();
            for (AiV2Models.EventView view : channel.events) {
                if (view.seq() > seq) {
                    out.add(view);
                }
            }
            return out;
        }
    }

    @Override
    public Optional<AiV2Models.EventView> last(String requestId) {
        Channel channel = channels.get(requestId);
        if (channel == null) {
            return Optional.empty();
        }
        synchronized (channel) {
            return channel.events.isEmpty() ? Optional.empty()
                    : Optional.of(channel.events.get(channel.events.size() - 1));
        }
    }

    @Override
    public boolean terminal(String requestId) {
        Channel channel = channels.get(requestId);
        if (channel == null) {
            return false;
        }
        synchronized (channel) {
            return channel.terminal;
        }
    }

    @Override
    public void subscribe(String requestId, long afterSeq, Consumer<AiV2Models.EventView> listener) {
        if (listener == null) {
            return;
        }
        Channel channel = channels.computeIfAbsent(requestId, key -> new Channel());
        synchronized (channel) {
            // 先补发，再挂监听：两步在同一把锁里完成，回放与实时之间不会漏也不会重。
            for (AiV2Models.EventView view : channel.events) {
                if (view.seq() > afterSeq) {
                    notifySafely(listener, view);
                }
            }
            channel.listeners.add(listener);
        }
    }

    @Override
    public void unsubscribe(String requestId, Consumer<AiV2Models.EventView> listener) {
        Channel channel = channels.get(requestId);
        if (channel != null) {
            channel.listeners.remove(listener);
        }
    }

    @Override
    public void close(String requestId) {
        channels.remove(requestId);
    }

    /** 测试观测：某请求已写入的事件数。 */
    public int size(String requestId) {
        Channel channel = channels.get(requestId);
        if (channel == null) {
            return 0;
        }
        synchronized (channel) {
            return channel.events.size();
        }
    }

    /** 测试观测：事件名序列。 */
    public List<String> eventNames(String requestId) {
        List<String> names = new ArrayList<>();
        for (AiV2Models.EventView view : after(requestId, 0)) {
            names.add(view.event());
        }
        return names;
    }

    private void notifySafely(Consumer<AiV2Models.EventView> listener, AiV2Models.EventView view) {
        try {
            listener.accept(view);
        } catch (RuntimeException ignored) {
            // 单个订阅者断线不影响其他订阅者与主链路
        }
    }

    /** 便于调试：事件日志快照（按请求）。 */
    public Map<String, Integer> sizes() {
        Map<String, Integer> out = new LinkedHashMap<>();
        channels.forEach((key, channel) -> {
            synchronized (channel) {
                out.put(key, channel.events.size());
            }
        });
        return out;
    }
}
