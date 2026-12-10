package com.xiaomi.eagle.ai.v2;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 请求记录持久化端口。
 *
 * <p>所有状态迁移都是「条件更新」：领取只改 PENDING，终态只改由同一 worker/代次持有的 RUNNING。
 * 取消必须连未开始的 PENDING 也能终止，因此单独一个入口。多副本下由 {@code worker_id + attempts}
 * 组成执行者与代次，只有当前持有者能续租、写终态或发成功事件。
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

    /**
     * 原子领取：PENDING → RUNNING，同时写入 workerId、租约，并把 attempts+1 作为执行代次。
     * 返回被领取记录（含确切代次）；空表示已被其他实例抢走或已不处于 PENDING。
     */
    Optional<AiRequestRecord> claim(String id, String workerId, Instant now, Instant leaseUntil);

    /**
     * 续租：只允许仍处于 RUNNING、同一 workerId、同一代次，且原租约在当前时刻仍有效
     * （{@code lease_expires_at > now}，等于当前时刻已过期）的执行者延长租约。
     *
     * <p>JPA 实现必须在同一条条件 UPDATE 里用数据库时钟判断原到期时间，
     * 不能使用应用侧预采样时间，否则行锁等待会让过期请求用旧样本复活。
     * false 表示租约已失效/被接管，调用方必须停止执行并放弃终态写入。
     */
    boolean renew(String id, String workerId, int generation, Instant now, Instant leaseUntil);

    /**
     * 由持有者提交终态：条件为 RUNNING + 同一 workerId + 同一代次。
     * 返回 false 表示已失去执行权，不得再写会话或发成功事件。
     */
    boolean finishClaimed(String id, String workerId, int generation, String state, String errorCode,
                          String reason, String answerJson, Integer modelCalls, Integer toolCalls,
                          Instant finishedAt);

    /**
     * 回收过期 RUNNING：条件为 RUNNING + 租约已过期（null 租约不回收）。
     * 只有 CAS 成功的实例可以写 INTERRUPTED 终态并发事件。
     */
    boolean reclaimExpired(String id, Instant now, String errorCode, String reason);

    /** 扫描已过期且仍为 RUNNING 的记录；无租约的历史记录不在此列，需单独对账。 */
    List<AiRequestRecord> findExpiredRunning(Instant now, int limit);

    /** 可重新分派的 PENDING（领取条件仍由 {@link #claim} 保证唯一）。 */
    List<AiRequestRecord> findDispatchablePending(Instant now, int limit);

    /** 兼容旧调用的无条件领取（仅测试/迁移使用），生产执行器使用 {@link #claim}。 */
    boolean markRunning(String id, Instant startedAt);

    /** 兼容旧调用的终态提交（仅测试/迁移使用）。 */
    boolean finish(String id, String state, String errorCode, String reason, String answerJson,
                   Integer modelCalls, Integer toolCalls, Instant finishedAt);

    /**
     * PENDING/RUNNING → CANCELLED；返回是否真的写入。
     * 取消是用户意图，不要求执行代次；成功后续租/终态条件自然失效。
     */
    boolean cancel(String id, String errorCode, String reason, Integer modelCalls, Integer toolCalls,
                   Instant finishedAt);

    /** 固定请求级配置版本（先写摘要再执行，重启后仍能追溯用了哪版提示词）。 */
    boolean pinSnapshot(String id, String effectiveConfigVersion);
}
