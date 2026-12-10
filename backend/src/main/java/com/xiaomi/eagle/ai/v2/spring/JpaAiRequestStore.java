package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiRequestStatus;
import com.xiaomi.eagle.ai.v2.AiRequestStore;
import com.xiaomi.eagle.ai.v2.AiV2Exception;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** MySQL 实现：所有迁移都是条件 UPDATE，返回 0 行即表示被别人抢占。 */
@Repository
public class JpaAiRequestStore implements AiRequestStore {

    private final AiRequestEntityRepository repository;

    public JpaAiRequestStore(AiRequestEntityRepository repository) {
        this.repository = repository;
    }

    @Override
    public Optional<AiRequestRecord> findByOwnerAndRequestId(String ownerHash, String requestId) {
        return repository.findByOwnerHashAndRequestId(ownerHash, requestId).map(this::toRecord);
    }

    @Override
    public Optional<AiRequestRecord> findById(String id) {
        return repository.findById(id).map(this::toRecord);
    }

    @Override
    public Optional<AiRequestRecord> findActiveBySession(String ownerHash, String sessionId) {
        return repository.findFirstByOwnerHashAndSessionIdAndStatusInOrderByCreatedAtAsc(ownerHash, sessionId,
                List.of(AiRequestStatus.PENDING.name(), AiRequestStatus.RUNNING.name())).map(this::toRecord);
    }

    @Override
    public List<AiRequestRecord> findByStatus(String status, int limit) {
        return repository.findByStatusOrderByCreatedAtAsc(status, PageRequest.of(0, Math.max(1, limit)))
                .stream().map(this::toRecord).toList();
    }

    @Override
    @Transactional
    public AiRequestRecord insert(AiRequestRecord record) {
        try {
            return toRecord(repository.saveAndFlush(toEntity(record)));
        } catch (DataIntegrityViolationException e) {
            throw new AiV2Exception.DuplicateRequestException(record.getRequestId());
        }
    }

    @Override
    @Transactional
    public boolean markRunning(String id, Instant startedAt) {
        return repository.markRunning(id, startedAt) > 0;
    }

    @Override
    @Transactional
    public Optional<AiRequestRecord> claim(String id, String workerId, Instant now, Instant leaseUntil) {
        int claimed = repository.claim(id, workerId, now, leaseUntil);
        if (claimed <= 0) {
            return Optional.empty();
        }
        // 同事务内回读，拿到本次领取后的确切 attempts（执行代次）。
        return repository.findById(id).map(this::toRecord)
                .filter(record -> workerId != null && workerId.equals(record.getWorkerId()));
    }

    @Override
    @Transactional
    public boolean renew(String id, String workerId, int generation, Instant now, Instant leaseUntil) {
        // now 仅用于调用方语义一致性；数据库条件更新内部使用 CURRENT_TIMESTAMP 裁决。
        return repository.renew(id, workerId, generation, leaseUntil) > 0;
    }

    @Override
    @Transactional
    public boolean finishClaimed(String id, String workerId, int generation, String state, String errorCode,
                                 String reason, String answerJson, Integer modelCalls, Integer toolCalls,
                                 Instant finishedAt) {
        return repository.finishClaimed(id, workerId, generation, state, errorCode, reason, answerJson,
                modelCalls, toolCalls, finishedAt) > 0;
    }

    @Override
    @Transactional
    public boolean reclaimExpired(String id, Instant now, String errorCode, String reason) {
        return repository.reclaimExpired(id, now, errorCode, reason) > 0;
    }

    @Override
    public List<AiRequestRecord> findExpiredRunning(Instant now, int limit) {
        return repository.findExpiredRunning(now, PageRequest.of(0, Math.max(1, limit)))
                .stream().map(this::toRecord).toList();
    }

    @Override
    public List<AiRequestRecord> findDispatchablePending(Instant now, int limit) {
        return repository.findDispatchablePending(PageRequest.of(0, Math.max(1, limit)))
                .stream().map(this::toRecord).toList();
    }

    @Override
    @Transactional
    public boolean finish(String id, String state, String errorCode, String reason, String answerJson,
                          Integer modelCalls, Integer toolCalls, Instant finishedAt) {
        return repository.finish(id, state, errorCode, reason, answerJson, modelCalls, toolCalls, finishedAt) > 0;
    }

    @Override
    @Transactional
    public boolean cancel(String id, String errorCode, String reason, Integer modelCalls, Integer toolCalls,
                          Instant finishedAt) {
        return repository.cancel(id, errorCode, reason, modelCalls, toolCalls, finishedAt) > 0;
    }

    @Override
    @Transactional
    public boolean pinSnapshot(String id, String effectiveConfigVersion) {
        return repository.pinSnapshot(id, effectiveConfigVersion) > 0;
    }

    private AiRequestRecord toRecord(AiRequestEntity entity) {
        AiRequestRecord record = new AiRequestRecord();
        record.setId(entity.getId());
        record.setOwnerHash(entity.getOwnerHash());
        record.setSessionId(entity.getSessionId());
        record.setRequestId(entity.getRequestId());
        record.setQuestion(entity.getQuestion());
        record.setLocale(entity.getLocale());
        record.setDigest(entity.getDigest());
        record.setBusinessDate(entity.getBusinessDate());
        record.setSku(entity.getSku());
        record.setDatasetKey(entity.getDatasetKey());
        record.setContextJson(entity.getContextJson());
        record.setRouteHintJson(entity.getRouteHintJson());
        record.setDraftId(entity.getDraftId());
        record.setDraftVersion(entity.getDraftVersion());
        record.setCreatedAt(entity.getCreatedAt());
        record.setStatus(entity.getStatus());
        record.setErrorCode(entity.getErrorCode());
        record.setReason(entity.getReason());
        record.setSnapshotVersion(entity.getSnapshotVersion());
        record.setAnswerJson(entity.getAnswerJson());
        record.setModelCalls(entity.getModelCalls());
        record.setToolCalls(entity.getToolCalls());
        record.setAttempts(entity.getAttempts());
        record.setStartedAt(entity.getStartedAt());
        record.setFinishedAt(entity.getFinishedAt());
        record.setWorkerId(entity.getWorkerId());
        record.setLeaseExpiresAt(entity.getLeaseExpiresAt());
        return record;
    }

    private AiRequestEntity toEntity(AiRequestRecord record) {
        AiRequestEntity entity = new AiRequestEntity();
        entity.setId(record.getId());
        entity.setOwnerHash(record.getOwnerHash());
        entity.setSessionId(record.getSessionId());
        entity.setRequestId(record.getRequestId());
        entity.setQuestion(record.getQuestion());
        entity.setLocale(record.getLocale());
        entity.setDigest(record.getDigest());
        entity.setBusinessDate(record.getBusinessDate());
        entity.setSku(record.getSku());
        entity.setDatasetKey(record.getDatasetKey());
        entity.setContextJson(record.getContextJson());
        entity.setRouteHintJson(record.getRouteHintJson());
        entity.setDraftId(record.getDraftId());
        entity.setDraftVersion(record.getDraftVersion());
        entity.setCreatedAt(record.getCreatedAt());
        entity.setStatus(record.getStatus());
        entity.setErrorCode(record.getErrorCode());
        entity.setReason(record.getReason());
        entity.setSnapshotVersion(record.getSnapshotVersion());
        entity.setAnswerJson(record.getAnswerJson());
        entity.setModelCalls(record.getModelCalls());
        entity.setToolCalls(record.getToolCalls());
        entity.setAttempts(record.getAttempts());
        entity.setStartedAt(record.getStartedAt());
        entity.setFinishedAt(record.getFinishedAt());
        entity.setWorkerId(record.getWorkerId());
        entity.setLeaseExpiresAt(record.getLeaseExpiresAt());
        return entity;
    }
}
