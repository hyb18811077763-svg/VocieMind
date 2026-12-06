package com.xiaomi.eagle.ai.v2;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 请求记录持久化端口。
 *
 * <p>所有状态迁移都是「条件更新」：{@code markRunning} 只改 PENDING，{@code finish} 只改 RUNNING。
 * 这样取消与成功谁先提交谁赢，另一方拿到 0 行且不得再写消息/发成功事件。
 *
 * <p>读写都用主键 id（UUID）：同一 requestId 可能出现在不同 owner 下，
 * 只有 id 能唯一确定一行；对外接口仍以 (owner, requestId) 做归属校验。
 */
public interface AiRequestStore {

    Optional<AiRequestRecord> findByOwnerAndRequestId(String ownerHash, String requestId);

    Optional<AiRequestRecord> findById(String id);

    /** 同会话唯一的进行中请求（PENDING/RUNNING），用于单飞判定。 */
    Optional<AiRequestRecord> findActiveBySession(String ownerHash, String sessionId);

    List<AiRequestRecord> findByStatus(String status, int limit);

    /** 插入新请求；撞唯一约束抛 {@link AiV2Exception.DuplicateRequestException}。 */
    AiRequestRecord insert(AiRequestRecord record);

    /** PENDING → RUNNING，attempts+1；返回是否抢到。 */
    boolean markRunning(String id, Instant startedAt);

    /** RUNNING → 终态；返回是否真的写入（被取消抢占则 false）。 */
    boolean finish(String id, String state, String errorCode, String reason, String answerJson,
                   Integer modelCalls, Integer toolCalls, Instant finishedAt);

    /**
     * PENDING/RUNNING → CANCELLED；返回是否真的写入。
     *
     * <p>单独一个方法而不是放宽 {@link #finish}：成功收尾只能从 RUNNING 提交，
     * 取消必须连「还没开始执行」的 PENDING 也能终止，否则用户点了停止却一直排队。
     */
    boolean cancel(String id, String errorCode, String reason, Integer modelCalls, Integer toolCalls,
                   Instant finishedAt);

    /** 固定请求级配置版本（先写摘要再执行，重启后仍能追溯用了哪版提示词）。 */
    boolean pinSnapshot(String id, String effectiveConfigVersion);
}
