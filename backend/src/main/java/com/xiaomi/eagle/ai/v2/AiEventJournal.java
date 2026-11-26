package com.xiaomi.eagle.ai.v2;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 请求事件日志：SSE 只订阅这里，绝不触发执行。
 *
 * <p>关键约束：
 * <ul>
 *   <li>seq 由日志唯一分配，重连时 {@code after(seq)} 严格递增，客户端按 seq 去重；</li>
 *   <li>{@link #subscribe} 必须原子完成「补发 + 挂监听」，否则回放与实时之间会漏事件；</li>
 *   <li>终态事件只允许一条：取消与成功竞态时先写入者胜出。</li>
 * </ul>
 */
public interface AiEventJournal {

    long append(String requestId, String sessionId, String event, Map<String, Object> data);

    /** 终态事件去重：已存在终态时返回既有 seq，不重复追加。 */
    long appendTerminal(String requestId, String sessionId, String event, Map<String, Object> data);

    List<AiV2Models.EventView> after(String requestId, long seq);

    Optional<AiV2Models.EventView> last(String requestId);

    boolean terminal(String requestId);

    /**
     * 原子回放 {@code afterSeq} 之后的事件并挂上监听；监听期间新事件继续推送。
     * 监听器抛异常不影响其他订阅者。
     */
    void subscribe(String requestId, long afterSeq, Consumer<AiV2Models.EventView> listener);

    void unsubscribe(String requestId, Consumer<AiV2Models.EventView> listener);

    /** 请求结束后释放事件缓冲（保留终态判定的极短窗口由调用方决定）。 */
    void close(String requestId);
}
