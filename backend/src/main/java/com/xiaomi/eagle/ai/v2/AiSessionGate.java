package com.xiaomi.eagle.ai.v2;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话单飞门：同一会话同时只允许一个进行中请求。
 *
 * <p>为什么用内存门而不是只查数据库：数据库的「查不到活动请求 → 插入」之间存在竞态，
 * 两个并发提交会各查到空再各插一条。这里先原子占位，再由数据库唯一约束兜底；
 * 进程重启后内存门为空，由「RUNNING→FAILED / PENDING 重跑」的恢复逻辑收敛。
 */
public class AiSessionGate {

    private final Map<String, String> active = new ConcurrentHashMap<>();

    public boolean acquire(String ownerHash, String sessionId, String requestId) {
        return active.putIfAbsent(key(ownerHash, sessionId), requestId) == null;
    }

    /** 只释放自己占的那一格：另一个请求的清理不能把当前请求放跑。 */
    public void release(String ownerHash, String sessionId, String requestId) {
        active.remove(key(ownerHash, sessionId), requestId);
    }

    public Optional<String> activeRequest(String ownerHash, String sessionId) {
        return Optional.ofNullable(active.get(key(ownerHash, sessionId)));
    }

    /** 续租：只有当前持有者能延长；进程内实现没有 TTL，只校验归属。 */
    public boolean renew(String ownerHash, String sessionId, String requestId, long ttlSeconds) {
        return requestId != null && requestId.equals(active.get(key(ownerHash, sessionId)));
    }

    public int size() {
        return active.size();
    }

    public void clear() {
        active.clear();
    }

    private String key(String ownerHash, String sessionId) {
        return (ownerHash == null ? "" : ownerHash) + "|" + (sessionId == null ? "" : sessionId);
    }
}
