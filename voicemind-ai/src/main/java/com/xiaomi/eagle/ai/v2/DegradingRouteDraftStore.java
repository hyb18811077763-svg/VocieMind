package com.xiaomi.eagle.ai.v2;

import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Optional;

/**
 * 草案存储降级壳：主存储（Redis/内存）不可用时回落 MySQL，并把降级事实记录在 claim 结果里。
 *
 * <p>为什么不做静默兜底：草案一旦落到另一套存储，TTL 与版本语义都可能不同；
 * 调用方（响应体/运行记录）必须能说明「本次补参走了降级路径」，否则线上排查无从下手。
 */
@Slf4j
public class DegradingRouteDraftStore implements AiRouteDraftStore {

    private final AiRouteDraftStore primary;
    private final AiRouteDraftStore fallback;
    private volatile String lastDegradeReason;
    private volatile long degradedCount;

    public DegradingRouteDraftStore(AiRouteDraftStore primary, AiRouteDraftStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public AiV2Models.ClarificationDraft save(AiV2Models.ClarificationDraft draft) {
        try {
            return primary.save(draft);
        } catch (RuntimeException e) {
            degrade("save", e);
            return fallback.save(draft);
        }
    }

    @Override
    public Optional<AiV2Models.ClarificationDraft> peek(String sessionId, Instant now) {
        try {
            return primary.peek(sessionId, now);
        } catch (RuntimeException e) {
            degrade("peek", e);
            return fallback.peek(sessionId, now);
        }
    }

    @Override
    public AiV2Models.DraftClaim claim(String sessionId, String draftId, Long expectedVersion, Instant now) {
        try {
            return primary.claim(sessionId, draftId, expectedVersion, now);
        } catch (RuntimeException e) {
            degrade("claim", e);
            AiV2Models.DraftClaim claim = fallback.claim(sessionId, draftId, expectedVersion, now);
            return new AiV2Models.DraftClaim(claim.status(), claim.draft(), true);
        }
    }

    @Override
    public void discard(String sessionId) {
        try {
            primary.discard(sessionId);
        } catch (RuntimeException e) {
            degrade("discard", e);
        }
        try {
            // 两套存储都清：只清一边会留下「旧草案复活」。
            fallback.discard(sessionId);
        } catch (RuntimeException e) {
            degrade("discard-fallback", e);
        }
    }

    public String lastDegradeReason() {
        return lastDegradeReason;
    }

    public long degradedCount() {
        return degradedCount;
    }

    private void degrade(String operation, RuntimeException error) {
        lastDegradeReason = operation + ":" + error.getClass().getSimpleName();
        degradedCount++;
        log.warn("ai.v2.draft degraded op={} type={} msg={}", operation,
                error.getClass().getSimpleName(), error.getMessage());
    }
}
