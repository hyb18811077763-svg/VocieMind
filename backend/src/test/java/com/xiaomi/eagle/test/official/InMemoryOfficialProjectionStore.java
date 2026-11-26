package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存版投影状态机。
 *
 * <p>与 {@code MongoOfficialProjectionStore} 的条件更新语义逐条对齐（都是"filter 不满足就不改"），
 * 所以"抢占互斥 / 租约接管 / 版本推进后拒绝写入"这些结论是在<b>策略代码</b>上验证的，
 * 不是替身自己编的规则。
 */
public class InMemoryOfficialProjectionStore implements OfficialProjectionStore {

    private final Map<String, OfficialProjectionTask> docs = new LinkedHashMap<>();
    private boolean failWrites;
    private boolean failReads;
    private int allowedWrites = Integer.MAX_VALUE;
    private int writeAttempts;

    public void put(OfficialProjectionTask task) {
        docs.put(task.officialKey(), task);
    }

    public OfficialProjectionTask get(String key) {
        return docs.get(key);
    }

    public void setFailWrites(boolean failWrites) {
        this.failWrites = failWrites;
    }

    /** 模拟 Mongo 不可达（就绪检查必须把它归为 UNKNOWN + STORE_UNAVAILABLE，而不是 0 或 500）。 */
    public void setFailReads(boolean failReads) {
        this.failReads = failReads;
    }

    private void guardRead() {
        if (failReads) {
            throw new IllegalStateException("模拟 Mongo 读取失败");
        }
    }

    public int writeAttempts() {
        return writeAttempts;
    }

    /** 只允许前 n 次写入成功（用于证明"ES 写成功但状态没落"这条退出路径）。 */
    public void allowWrites(int n) {
        this.allowedWrites = n;
        this.writeAttempts = 0;
    }

    private void guardWrite() {
        writeAttempts++;
        if (failWrites || writeAttempts > allowedWrites) {
            throw new IllegalStateException("模拟 Mongo 写入失败");
        }
    }

    @Override
    public synchronized Optional<OfficialProjectionTask> find(String officialKey) {
        guardRead();
        return Optional.ofNullable(docs.get(officialKey));
    }

    @Override
    public synchronized List<OfficialProjectionTask> findByKeys(Collection<String> officialKeys) {
        guardRead();
        List<OfficialProjectionTask> out = new ArrayList<>();
        for (String key : officialKeys) {
            OfficialProjectionTask task = docs.get(key);
            if (task != null) {
                out.add(task);
            }
        }
        return out;
    }

    @Override
    public synchronized Optional<OfficialProjectionTask> findByTaskId(String taskId) {
        return docs.values().stream().filter(t -> t.taskId() != null && t.taskId().equals(taskId)).findFirst();
    }

    @Override
    public synchronized List<OfficialProjectionTask> findDue(long nowMs, int limit) {
        guardRead();
        List<OfficialProjectionTask> out = new ArrayList<>();
        for (OfficialProjectionTask task : docs.values()) {
            String state = task.state();
            if (OfficialProjectionStates.PROJECTED.equals(state) || state == null) {
                continue;
            }
            boolean due = task.task().nextAttemptAt() == null || task.task().nextAttemptAt() <= nowMs;
            if (OfficialProjectionStates.PENDING.equals(state) && due) {
                out.add(task);
            } else if (OfficialProjectionStates.FAILED.equals(state) && task.task().retryable() && due) {
                out.add(task);
            } else if (OfficialProjectionStates.CLAIMED.equals(state)
                    && task.task().leaseUntil() != null && task.task().leaseUntil() <= nowMs) {
                out.add(task);
            }
        }
        out.sort(Comparator.comparing(t -> t.task().nextAttemptAt() == null ? 0L : t.task().nextAttemptAt()));
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    @Override
    public synchronized Claim claim(String officialKey, String taskId, long expectedVersion, String claimId,
                                    long leaseUntilMs, int maxAttempts, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (current == null) {
            return Claim.NOT_FOUND;
        }
        if (OfficialProjectionStates.PROJECTED.equals(current.state())) {
            return Claim.DONE;
        }
        if (current.taskId() == null || !current.taskId().equals(taskId) || current.version() < expectedVersion) {
            return Claim.VERSION_MOVED;
        }
        String state = current.state();
        OfficialProjectionTask.SyncTask t = current.task();
        boolean due = t.nextAttemptAt() == null || t.nextAttemptAt() <= nowMs;
        boolean claimable;
        if (OfficialProjectionStates.PENDING.equals(state)) {
            claimable = due;
        } else if (OfficialProjectionStates.FAILED.equals(state)) {
            claimable = t.retryable() && t.attempts() < Math.max(1, maxAttempts) && due;
        } else if (OfficialProjectionStates.CLAIMED.equals(state)) {
            claimable = t.leaseUntil() == null || t.leaseUntil() <= nowMs || claimId.equals(t.claimId())
                    // 与 MongoOfficialProjectionStore 一致：【仅兼容历史数据】旧的 off-notifier-* 派发租约
                    // 可被投影器接管；新流程把发送资格放在 sendClaimId 上，不再产生该状态
                    || (t.claimId() != null && t.claimId().startsWith("off-notifier-"));
        } else {
            claimable = false;
        }
        if (!claimable) {
            // 与 Mongo 实现的 diagnose() 对齐：有效租约被他人持有 = HELD_BY_OTHER，其余才是 NOT_CLAIMABLE
            if (OfficialProjectionStates.CLAIMED.equals(state) && t.leaseUntil() != null
                    && t.leaseUntil() > nowMs && !claimId.equals(t.claimId())
                    && !(t.claimId() != null && t.claimId().startsWith("off-notifier-"))) {
                return Claim.HELD_BY_OTHER;
            }
            return Claim.NOT_CLAIMABLE;
        }
        docs.put(officialKey, current.withTask(t.toBuilder()
                .state(OfficialProjectionStates.CLAIMED)
                .leaseOwner(claimId)
                .leaseUntil(leaseUntilMs)
                .claimId(claimId)
                .build()));
        return Claim.CLAIMED;
    }

    // ------------------------------------------------- 发送资格（与投影租约隔离）

    @Override
    public synchronized boolean claimDispatch(String officialKey, String taskId, long version, String sendToken,
                                              long leaseUntilMs, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (current == null || current.task() == null || sendToken == null) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        if (current.taskId() == null || !current.taskId().equals(taskId) || current.version() != version) {
            return false;
        }
        String state = current.state();
        if (OfficialProjectionStates.PROJECTED.equals(state) || OfficialProjectionStates.QUARANTINED.equals(state)) {
            return false;   // 已无同步义务
        }
        // 与 Mongo 同语义：state=PENDING 只是"还有活干"，发送槽还必须空着（或已过期 / 就是自己）
        boolean sendSlotFree = t.sendClaimId() == null
                || !t.sendLeaseActive(nowMs)
                || sendToken.equals(t.sendClaimId());
        if (!sendSlotFree) {
            return false;
        }
        docs.put(officialKey, current.withTask(t.toBuilder()
                .sendClaimId(sendToken)
                .sendLeaseUntil(leaseUntilMs)
                .sendVersion(version)
                .sendToken(sendToken)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean markDispatched(String officialKey, String taskId, long version, String sendToken,
                                               String mqMsgId, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (current == null || current.task() == null) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        // 与 Mongo 一致：版本严格相等 + 发送令牌/版本匹配，任一不满足一个字段都不写
        if (current.taskId() == null || !current.taskId().equals(taskId) || current.version() != version
                || t.sendVersion() == null || t.sendVersion() != version
                || !sendToken.equals(t.sendClaimId())) {
            return false;
        }
        docs.put(officialKey, current.withTask(t.toBuilder()
                .mqMsgId(mqMsgId)
                .dispatchedAt(nowMs)
                .sendClaimId(null)
                .sendLeaseUntil(null)
                .sendVersion(null)
                .sendToken(null)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean releaseDispatch(String officialKey, String taskId, long version, String sendToken,
                                                long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (current == null || current.task() == null) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        if (current.taskId() == null || !current.taskId().equals(taskId) || current.version() != version
                || !sendToken.equals(t.sendClaimId())) {
            return false;
        }
        docs.put(officialKey, current.withTask(t.toBuilder()
                .sendClaimId(null)
                .sendLeaseUntil(null)
                .sendVersion(null)
                .sendToken(null)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean markProjected(String officialKey, String taskId, String claimId, long version,
                                              Long commentId, Long esVersion, boolean stale, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (!matches(current, taskId, claimId, version)) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        docs.put(officialKey, current.withTask(t.toBuilder()
                .state(OfficialProjectionStates.PROJECTED)
                .commentId(commentId == null ? t.commentId() : commentId)
                .lastError(null)
                .nextAttemptAt(null)
                .leaseOwner(null)
                .leaseUntil(null)
                .claimId(null)
                .projectedAt(nowMs)
                .esVersion(esVersion)
                .stale(stale)
                .retryable(true)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean markFailedAttempt(String officialKey, String taskId, String claimId,
                                                  long version, int newAttempts, String error, boolean permanent,
                                                  long nextAttemptAtMs, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (!matches(current, taskId, claimId, version)) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        boolean terminal = permanent || nextAttemptAtMs <= 0;
        docs.put(officialKey, current.withTask(t.toBuilder()
                .state(terminal ? OfficialProjectionStates.FAILED : OfficialProjectionStates.PENDING)
                .attempts(newAttempts)
                .lastError(error)
                .nextAttemptAt(terminal ? null : nextAttemptAtMs)
                .leaseOwner(null)
                .leaseUntil(null)
                .claimId(null)
                .retryable(!permanent)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean quarantine(String officialKey, String taskId, String claimId, long version,
                                           String reason, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (!matches(current, taskId, claimId, version)) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        docs.put(officialKey, current.withTask(t.toBuilder()
                .state(OfficialProjectionStates.QUARANTINED)
                .lastError(reason)
                .nextAttemptAt(null)
                .leaseOwner(null)
                .leaseUntil(null)
                .claimId(null)
                .retryable(false)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean recordDispatch(String officialKey, String taskId, long version, String mqMsgId,
                                               long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (current == null || current.taskId() == null || !current.taskId().equals(taskId)
                || current.version() > version) {
            return false;
        }
        if (OfficialProjectionStates.PROJECTED.equals(current.state())) {
            return false;   // 已消费完成：回执不得覆盖终态
        }
        OfficialProjectionTask.SyncTask t = current.task();
        docs.put(officialKey, current.withTask(t.toBuilder()
                .mqMsgId(mqMsgId)
                .dispatchedAt(nowMs)
                .build()));
        return true;
    }

    @Override
    public synchronized boolean requeue(String officialKey, String expectedTaskId, long expectedVersion,
                                        String operator, String reason, long nowMs) {
        guardWrite();
        OfficialProjectionTask current = docs.get(officialKey);
        if (current == null || current.taskId() == null || !current.taskId().equals(expectedTaskId)
                || current.version() != expectedVersion) {
            return false;
        }
        OfficialProjectionTask.SyncTask t = current.task();
        docs.put(officialKey, current.withTask(t.toBuilder()
                .state(OfficialProjectionStates.PENDING)
                .attempts(0)
                .lastError("requeue by " + operator + ": " + reason)
                .nextAttemptAt(nowMs)
                .leaseOwner(null)
                .leaseUntil(null)
                .claimId(null)
                .retryable(true)
                .build()));
        return true;
    }

    @Override
    public synchronized List<OfficialProjectionTask> browse(String datasetKey, String state, int limit) {
        guardRead();
        List<OfficialProjectionTask> out = new ArrayList<>();
        for (OfficialProjectionTask task : docs.values()) {
            if (datasetKey != null && !datasetKey.equals(task.datasetKey())) {
                continue;
            }
            if (state != null && !state.equals(task.state())) {
                continue;
            }
            out.add(task);
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    @Override
    public synchronized Map<String, Long> countByState(String datasetKey) {
        return countByState(datasetKey, null, null, null);
    }

    /**
     * 范围版计数：与 Mongo 的 filter 语义一致（dataset + sku + publishEpochMs 左闭右开）。
     *
     * <p>范围判定必须走这一条：全数据集 3 条不等于 SKU 7002 当天有 3 条。
     */
    @Override
    public synchronized Map<String, Long> countByState(String datasetKey, String sku, Long fromEpochMs,
                                                      Long toEpochMs) {
        guardRead();
        Map<String, Long> out = new LinkedHashMap<>();
        for (String state : List.of(OfficialProjectionStates.PENDING, OfficialProjectionStates.CLAIMED,
                OfficialProjectionStates.PROJECTED, OfficialProjectionStates.FAILED,
                OfficialProjectionStates.QUARANTINED)) {
            out.put(state, 0L);
        }
        for (OfficialProjectionTask task : docs.values()) {
            if (datasetKey != null && !datasetKey.equals(task.datasetKey())) {
                continue;
            }
            if (sku != null && !sku.isBlank() && !sku.trim().equals(task.sku())) {
                continue;
            }
            if (fromEpochMs != null && task.publishEpochMs() < fromEpochMs) {
                continue;
            }
            if (toEpochMs != null && task.publishEpochMs() >= toEpochMs) {
                continue;
            }
            if (task.state() != null) {
                out.merge(task.state(), 1L, Long::sum);
            }
        }
        return out;
    }

    private boolean matches(OfficialProjectionTask current, String taskId, String claimId, long version) {
        return current != null
                && current.taskId() != null && current.taskId().equals(taskId)
                && OfficialProjectionStates.CLAIMED.equals(current.state())
                && claimId.equals(current.task().claimId())
                && current.version() == version;
    }
}
