package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.v2.AiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.RouteHints;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * MySQL 草案实现（降级目标）。领取用悲观锁 + 删除，保证同一版本只能成功一次。
 */
@Repository
public class JpaAiRouteDraftStore implements AiRouteDraftStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AiRouteDraftEntityRepository repository;

    public JpaAiRouteDraftStore(AiRouteDraftEntityRepository repository) {
        this.repository = repository;
    }

    @Override
    @Transactional
    public AiV2Models.ClarificationDraft save(AiV2Models.ClarificationDraft draft) {
        Optional<AiRouteDraftEntity> existing = repository.findBySessionId(draft.sessionId());
        long version = existing.map(entity -> entity.getVersion() + 1).orElse(Math.max(1L, draft.version()));
        AiRouteDraftEntity entity = existing.orElseGet(AiRouteDraftEntity::new);
        entity.setDraftId(draft.draftId());
        entity.setSessionId(draft.sessionId());
        entity.setVersion(version);
        entity.setQuestion(draft.question());
        entity.setIntentJson(RouteHints.encode(draft.intent()));
        entity.setMissingFieldsJson(write(draft.missingFields()));
        entity.setCandidatesJson(write(draft.candidates()));
        entity.setFollowUps(draft.followUps());
        entity.setCreatedAt(draft.createdAt() == null ? Instant.now() : draft.createdAt());
        entity.setExpiresAt(draft.expiresAt());
        AiRouteDraftEntity saved = repository.saveAndFlush(entity);
        return toModel(saved);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<AiV2Models.ClarificationDraft> peek(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Optional<AiRouteDraftEntity> existing = repository.findBySessionId(sessionId);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        AiV2Models.ClarificationDraft draft = toModel(existing.get());
        Instant at = now == null ? Instant.now() : now;
        return draft.expired(at) ? Optional.empty() : Optional.of(draft);
    }

    @Override
    @Transactional
    public AiV2Models.DraftClaim claim(String sessionId, String draftId, Long expectedVersion, Instant now) {
        Optional<AiRouteDraftEntity> locked = repository.lockBySessionId(sessionId);
        if (locked.isEmpty()) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, null, false);
        }
        AiRouteDraftEntity entity = locked.get();
        AiV2Models.ClarificationDraft draft = toModel(entity);
        Instant at = now == null ? Instant.now() : now;
        if (draft.expired(at)) {
            repository.delete(entity);
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.EXPIRED, draft, false);
        }
        if (draftId != null && !draftId.equals(draft.draftId())) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, draft, false);
        }
        if (expectedVersion != null && expectedVersion != draft.version()) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.VERSION_MISMATCH, draft, false);
        }
        repository.delete(entity);
        repository.flush();
        return AiV2Models.DraftClaim.claimed(draft.claimedCopy(), false);
    }

    @Override
    @Transactional
    public void discard(String sessionId) {
        if (sessionId != null) {
            repository.deleteBySession(sessionId);
        }
    }

    private AiV2Models.ClarificationDraft toModel(AiRouteDraftEntity entity) {
        AiV2Models.RouteIntent intent = RouteHints.decode(entity.getIntentJson(), null);
        return new AiV2Models.ClarificationDraft(entity.getDraftId(), entity.getSessionId(),
                entity.getVersion(), entity.getQuestion(), intent, readList(entity.getMissingFieldsJson()),
                readList(entity.getCandidatesJson()), entity.getFollowUps(), entity.getCreatedAt(),
                entity.getExpiresAt());
    }

    private String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value == null ? List.of() : value);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> readList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }
}
