package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * SSE 订阅端：只读事件日志，绝不触发执行。
 *
 * <p>连接顺序：先发 snapshot（持久状态 + 已落库答案）→ 再补发 seq 之后的事件 → 最后挂实时监听。
 * 回放与订阅在日志内部原子完成，所以断线重连既不会漏事件，也不会收到重复事件（客户端还可按 seq 去重）。
 *
 * <p>断线不取消：订阅者离开只清理 emitter，请求继续执行到终态；重新连上就能拿到完整事件。
 */
@Slf4j
@Component
public class AiRequestSseSupport {

    private final AiEventJournal journal;
    private final ThreadPoolTaskScheduler scheduler;
    private final long timeoutMs;

    public AiRequestSseSupport(AiEventJournal journal,
                               @Qualifier("aiHeartbeat") ThreadPoolTaskScheduler scheduler,
                               @Value("${eagle.ai.v2.sse-timeout-ms:60000}") long timeoutMs) {
        this.journal = journal;
        this.scheduler = scheduler;
        this.timeoutMs = timeoutMs < 5_000L ? 60_000L : timeoutMs;
    }

    public SseEmitter open(String internalId, AiV2Models.RequestView view, long afterSeq) {
        String requestId = view.requestId();
        SseEmitter emitter = new SseEmitter(timeoutMs);
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean terminalSent = new AtomicBoolean(false);

        Consumer<AiV2Models.EventView> listener = event -> {
            if (done.get()) {
                return;
            }
            boolean sent = send(emitter, event);
            if (sent && event.terminal()) {
                terminalSent.set(true);
                finish(emitter, done);
            }
        };
        ScheduledFuture<?> heartbeat = scheduler.scheduleAtFixedRate(() -> {
            try {
                emitter.send(SseEmitter.event().comment("keepalive"));
            } catch (Exception ignored) {
                // 断连后由 completion/error 回调清理
            }
        }, Duration.ofSeconds(15));

        Runnable cleanup = () -> {
            heartbeat.cancel(false);
            journal.unsubscribe(internalId, listener);
        };
        emitter.onCompletion(() -> {
            done.set(true);
            cleanup.run();
        });
        emitter.onTimeout(() -> {
            done.set(true);
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(e -> {
            done.set(true);
            cleanup.run();
            log.debug("ai.v2 sse error requestId={} type={}", requestId, e.getClass().getSimpleName());
        });

        sendSnapshot(emitter, view);
        journal.subscribe(internalId, afterSeq, listener);

        if (!terminalSent.get() && view.terminal()) {
            // 事件日志可能已经被进程重启清空：用持久答案补一条终态，避免客户端永久等待。
            sendSyntheticTerminal(emitter, view);
            finish(emitter, done);
        }
        return emitter;
    }

    private void sendSnapshot(SseEmitter emitter, AiV2Models.RequestView view) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("requestId", view.requestId());
        snapshot.put("sessionId", view.sessionId());
        snapshot.put("state", view.state());
        snapshot.put("locale", view.locale());
        snapshot.put("question", view.question());
        snapshot.put("errorCode", view.errorCode());
        snapshot.put("reason", view.reason());
        snapshot.put("configVersion", view.snapshotVersion());
        snapshot.put("modelCalls", view.modelCalls());
        snapshot.put("toolCalls", view.toolCalls());
        snapshot.put("terminal", view.terminal());
        snapshot.put("answer", view.answer());
        snapshot.put("event", "snapshot");
        try {
            emitter.send(SseEmitter.event().id("0").name("snapshot").data(snapshot));
        } catch (Exception e) {
            log.debug("ai.v2 snapshot send failed requestId={}", view.requestId());
        }
    }

    private void sendSyntheticTerminal(SseEmitter emitter, AiV2Models.RequestView view) {
        String event = switch (view.state()) {
            case "SUCCEEDED" -> "completed";
            case "FAILED" -> "failed";
            default -> "cancelled";
        };
        Map<String, Object> data = new LinkedHashMap<>(view.answer());
        data.putIfAbsent("code", view.errorCode());
        data.putIfAbsent("message", view.reason());
        data.put("requestId", view.requestId());
        data.put("sessionId", view.sessionId());
        data.put("event", event);
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
        } catch (Exception ignored) {
            // 已断连
        }
    }

    private boolean send(SseEmitter emitter, AiV2Models.EventView event) {
        try {
            emitter.send(SseEmitter.event().id(String.valueOf(event.seq())).name(event.event())
                    .data(event.data()));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void finish(SseEmitter emitter, AtomicBoolean done) {
        if (done.compareAndSet(false, true)) {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // 已断连
            }
        }
    }
}
