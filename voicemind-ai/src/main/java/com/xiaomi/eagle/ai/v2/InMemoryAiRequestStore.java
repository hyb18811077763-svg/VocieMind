package com.xiaomi.eagle.ai.v2;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 内存请求库：单测与「无数据库」本地运行的默认实现。
 *
 * <p>语义必须与 JPA 实现一致：唯一约束 (owner, requestId)、条件迁移只允许从期望状态出发、
 * 读取一律返回副本。锁粒度是整库（测试规模足够），生产由行级条件更新承担。
 */
public class InMemoryAiRequestStore implements AiRequestStore {

    private final Map<String, AiRequestRecord> byId = new LinkedHashMap<>();
    private final Map<String, String> ownerRequestIndex = new LinkedHashMap<>();
    private final Object lock = new Object();

    @Override
    public Optional<AiRequestRecord> findByOwnerAndRequestId(String ownerHash, String requestId) {
        synchronized (lock) {
            String id = ownerRequestIndex.get(indexKey(ownerHash, requestId));
            AiRequestRecord record = id == null ? null : byId.get(id);
            return Optional.ofNullable(record).map(AiRequestRecord::copy);
        }
    }

    @Override
    public Optional<AiRequestRecord> findById(String id) {
        synchronized (lock) {
            return Optional.ofNullable(byId.get(id)).map(AiRequestRecord::copy);
        }
    }

    @Override
    public Optional<AiRequestRecord> findActiveBySession(String ownerHash, String sessionId) {
        synchronized (lock) {
            return byId.values().stream()
                    .filter(r -> r.active() && equal(ownerHash, r.getOwnerHash())
                            && equal(sessionId, r.getSessionId()))
                    .min(Comparator.comparing(AiRequestRecord::getCreatedAt))
                    .map(AiRequestRecord::copy);
        }
    }

    @Override
    public List<AiRequestRecord> findByStatus(String status, int limit) {
        synchronized (lock) {
            List<AiRequestRecord> out = new ArrayList<>();
            for (AiRequestRecord record : byId.values()) {
                if (record.getStatus().equals(status) && out.size() < Math.max(1, limit)) {
                    out.add(record.copy());
                }
            }
            return out;
        }
    }

    @Override
    public AiRequestRecord insert(AiRequestRecord record) {
        synchronized (lock) {
            String key = indexKey(record.getOwnerHash(), record.getRequestId());
            if (ownerRequestIndex.containsKey(key)) {
                throw new AiV2Exception.DuplicateRequestException(record.getRequestId());
            }
            if (record.getId() == null) {
                record.setId(UUID.randomUUID().toString());
            }
            if (record.getCreatedAt() == null) {
                record.setCreatedAt(Instant.now());
            }
            byId.put(record.getId(), record.copy());
            ownerRequestIndex.put(key, record.getId());
            return record.copy();
        }
    }

    @Override
    public boolean markRunning(String id, Instant startedAt) {
        synchronized (lock) {
            AiRequestRecord record = byId.get(id);
            if (record == null || !AiRequestStatus.PENDING.name().equals(record.getStatus())) {
                return false;
            }
            record.setStatus(AiRequestStatus.RUNNING.name());
            record.setStartedAt(startedAt);
            record.setAttempts(record.getAttempts() + 1);
            return true;
        }
    }

    @Override
    public boolean finish(String id, String state, String errorCode, String reason, String answerJson,
                          Integer modelCalls, Integer toolCalls, Instant finishedAt) {
        synchronized (lock) {
            AiRequestRecord record = byId.get(id);
            if (record == null || !AiRequestStatus.RUNNING.name().equals(record.getStatus())) {
                return false;
            }
            record.setStatus(state);
            record.setErrorCode(errorCode);
            record.setReason(reason);
            record.setAnswerJson(answerJson);
            record.setModelCalls(modelCalls);
            record.setToolCalls(toolCalls);
            record.setFinishedAt(finishedAt);
            return true;
        }
    }

    @Override
    public boolean cancel(String id, String errorCode, String reason, Integer modelCalls, Integer toolCalls,
                          Instant finishedAt) {
        synchronized (lock) {
            AiRequestRecord record = byId.get(id);
            if (record == null || !AiRequestStatus.isActive(record.getStatus())) {
                return false;
            }
            record.setStatus(AiRequestStatus.CANCELLED.name());
            record.setErrorCode(errorCode);
            record.setReason(reason);
            record.setAnswerJson(null);
            record.setModelCalls(modelCalls);
            record.setToolCalls(toolCalls);
            record.setFinishedAt(finishedAt);
            return true;
        }
    }

    @Override
    public boolean pinSnapshot(String id, String effectiveConfigVersion) {
        synchronized (lock) {
            AiRequestRecord record = byId.get(id);
            if (record == null) {
                return false;
            }
            record.setSnapshotVersion(effectiveConfigVersion);
            return true;
        }
    }

    /** 测试辅助：直接改写终态（模拟进程重启前的 RUNNING 残留）。 */
    public void forceStatus(String id, String status) {
        synchronized (lock) {
            AiRequestRecord record = byId.get(id);
            if (record != null) {
                record.setStatus(status);
            }
        }
    }

    public int size() {
        synchronized (lock) {
            return byId.size();
        }
    }

    private String indexKey(String ownerHash, String requestId) {
        return ownerHash + "|" + requestId;
    }

    private boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
