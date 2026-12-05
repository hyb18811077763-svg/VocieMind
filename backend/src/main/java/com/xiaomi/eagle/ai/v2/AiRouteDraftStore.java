package com.xiaomi.eagle.ai.v2;

import java.time.Instant;
import java.util.Optional;

/**
 * 待补参草案存储：会话级、带 TTL、带版本、领取原子且一次性。
 *
 * <p>生产环境首选 Redis（会话 key + TTL），Redis 不可用时降级到 MySQL 并把
 * {@code degraded=true} 透出到响应里，避免「悄悄换存储」导致排查无线索。
 */
public interface AiRouteDraftStore {

    /** 保存/覆盖当前会话草案；返回落库后的副本。 */
    AiV2Models.ClarificationDraft save(AiV2Models.ClarificationDraft draft);

    /**
     * 非消费式读取当前会话有效草案（供路由识别补参/新问题/取消，不删除草案）。
     */
    default Optional<AiV2Models.ClarificationDraft> peek(String sessionId, Instant now) {
        return Optional.empty();
    }

    /**
     * 原子领取：版本匹配且未过期才成功，成功后草案被消费（同版本不能领取两次）。
     * 传入 draftId=null 表示领取会话当前草案。
     */
    AiV2Models.DraftClaim claim(String sessionId, String draftId, Long expectedVersion, Instant now);

    /** 新问题到来：旧草案必须作废，不能让上一轮范围污染新话题。 */
    void discard(String sessionId);
}
