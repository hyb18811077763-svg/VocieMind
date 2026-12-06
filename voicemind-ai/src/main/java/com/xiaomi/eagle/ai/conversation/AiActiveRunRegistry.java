package com.xiaomi.eagle.ai.conversation;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本进程活动运行注册表：SSE 断线、删除会话、显式停止都从这里找到同一个上下文并取消。
 *
 * <p>只管理内存中的活动任务；数据库负责持久终态与幂等约束，二者不能互相替代。
 * 进程重启后注册表为空，由会话服务把残留 RUNNING 标成 PROCESS_INTERRUPTED。
 */
@Slf4j
@Component
public class AiActiveRunRegistry {

    private record Entry(String ownerHash, String requestId, String sessionId, AiRunContext context) {
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    private String key(String ownerHash, String requestId) {
        return ownerHash + "|" + requestId;
    }

    /** 登记活动任务；同一 requestId 重复登记返回 false，避免两路 worker 抢同一运行。 */
    public boolean register(String ownerHash, String requestId, String sessionId, AiRunContext context) {
        if (ownerHash == null || requestId == null || context == null) {
            return false;
        }
        return entries.putIfAbsent(key(ownerHash, requestId),
                new Entry(ownerHash, requestId, sessionId, context)) == null;
    }

    /** 取消单个运行；不存在或已完成返回 false。 */
    public boolean cancel(String ownerHash, String requestId, String reason) {
        Entry entry = entries.get(key(ownerHash, requestId));
        if (entry == null) {
            return false;
        }
        boolean changed = entry.context().cancel(reason);
        log.info("ai.registry cancel requestId={} session={} reason={} changed={}",
                requestId, entry.sessionId(), reason, changed);
        return changed;
    }

    public boolean cancelByRequestId(String requestId, String reason) {
        if (requestId == null) {
            return false;
        }
        boolean any = false;
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            if (e.getKey().endsWith("|" + requestId)) {
                any |= e.getValue().context().cancel(reason);
            }
        }
        return any;
    }

    /** 取消某会话下的全部活动运行（删除会话时使用）。 */
    public void cancelSession(String ownerHash, String sessionId, String reason) {
        for (Entry entry : entries.values()) {
            if (entry.ownerHash().equals(ownerHash) && sessionId != null
                    && sessionId.equals(entry.sessionId())) {
                entry.context().cancel(reason);
            }
        }
    }

    /** 任务真正结束后移除，避免注册表泄漏；未注册时静默返回。 */
    public void remove(String ownerHash, String requestId) {
        if (ownerHash == null || requestId == null) {
            return;
        }
        entries.remove(key(ownerHash, requestId));
    }

    public boolean active(String ownerHash, String requestId) {
        return entries.containsKey(key(ownerHash, requestId));
    }

    public AiRunContext get(String ownerHash, String requestId) {
        Entry entry = entries.get(key(ownerHash, requestId));
        return entry == null ? null : entry.context();
    }

    public int size() {
        return entries.size();
    }

    /** 测试清理用。 */
    public void clear() {
        entries.clear();
    }

    public List<String> requestIds(String ownerHash) {
        return entries.values().stream()
                .filter(e -> e.ownerHash().equals(ownerHash))
                .map(Entry::requestId)
                .toList();
    }
}
