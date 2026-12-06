package com.xiaomi.eagle.ai.v2;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 内存草案存储：Redis 的等价语义（会话 key、TTL、版本、领取一次）。
 *
 * <p>为什么可以单独存在：没接 Redis 时它就是「可选 Bean + 内存实现」；
 * 接了 Redis 也仍然保留它作为降级目标之一，测试不依赖任何外部进程。
 */
public class InMemoryAiRouteDraftStore implements AiRouteDraftStore {

    private final Map<String, AiV2Models.ClarificationDraft> drafts = new ConcurrentHashMap<>();
    private final Supplier<Instant> clock;
    private final Duration ttl;

    public InMemoryAiRouteDraftStore() {
        this(Instant::now, Duration.ofMinutes(15));
    }

    public InMemoryAiRouteDraftStore(Supplier<Instant> clock, Duration ttl) {
        this.clock = clock == null ? Instant::now : clock;
        this.ttl = ttl == null || ttl.isZero() || ttl.isNegative() ? Duration.ofMinutes(15) : ttl;
    }

    @Override
    public AiV2Models.ClarificationDraft save(AiV2Models.ClarificationDraft draft) {
        Instant now = clock.get();
        AiV2Models.ClarificationDraft existing = drafts.get(draft.sessionId());
        long version = existing == null ? Math.max(1L, draft.version()) : existing.version() + 1;
        AiV2Models.ClarificationDraft stored = new AiV2Models.ClarificationDraft(draft.draftId(),
                draft.sessionId(), version, draft.question(), draft.intent(), draft.missingFields(),
                draft.candidates(), draft.followUps(),
                draft.createdAt() == null ? now : draft.createdAt(),
                draft.expiresAt() == null ? now.plus(ttl) : draft.expiresAt());
        drafts.put(draft.sessionId(), stored);
        return stored;
    }

    @Override
    public synchronized AiV2Models.DraftClaim claim(String sessionId, String draftId, Long expectedVersion,
                                                    Instant now) {
        AiV2Models.ClarificationDraft draft = drafts.get(sessionId);
        if (draft == null) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, null, false);
        }
        if (draftId != null && !draftId.equals(draft.draftId())) {
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.MISSING, draft, false);
        }
        Instant at = now == null ? clock.get() : now;
        if (draft.expired(at)) {
            drafts.remove(sessionId, draft);
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.EXPIRED, draft, false);
        }
        if (expectedVersion != null && expectedVersion != draft.version()) {
            // 版本不一致不能覆盖：用户看到的候选可能已经过期，必须重新确认。
            return AiV2Models.DraftClaim.of(AiV2Models.DraftClaim.Status.VERSION_MISMATCH, draft, false);
        }
        drafts.remove(sessionId, draft);
        return AiV2Models.DraftClaim.claimed(draft.claimedCopy(), false);
    }

    @Override
    public void discard(String sessionId) {
        if (sessionId != null) {
            drafts.remove(sessionId);
        }
    }

    /** 测试/运维观测：当前草案（不消费）。 */
    public Optional<AiV2Models.ClarificationDraft> peek(String sessionId) {
        return Optional.ofNullable(drafts.get(sessionId));
    }

    @Override
    public Optional<AiV2Models.ClarificationDraft> peek(String sessionId, Instant now) {
        if (sessionId == null) {
            return Optional.empty();
        }
        AiV2Models.ClarificationDraft draft = drafts.get(sessionId);
        if (draft == null) {
            return Optional.empty();
        }
        Instant at = now == null ? clock.get() : now;
        if (draft.expired(at)) {
            drafts.remove(sessionId, draft);
            return Optional.empty();
        }
        return Optional.of(draft);
    }

    public int size() {
        return drafts.size();
    }
}
