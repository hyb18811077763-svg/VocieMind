package com.xiaomi.eagle.official.projection;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 投影状态机在 Mongo 上的原语（只有 CAS / 条件更新，不含业务判断）。
 *
 * <p><b>为什么把 CAS 放在存储层</b>：单测要证明"抢占互斥"，就必须让并发竞争的
 * 真实语义（条件更新只成功一次）走生产代码。策略层只决定"什么时候抢、抢到之后干什么"，
 * 存储层保证"抢不到就是抢不到"。
 *
 * <p>所有条件更新都带 {@code syncTask.taskId} + {@code syncTask.version} + 对应的资格令牌：
 * 投影写带 {@code claimId}，发送写带 {@code sendToken}（+ {@code sendVersion}）。
 * 版本换了（上游改判）或租约被别人接管，就拒绝写入 —— 这样迟到的消费者/通知器不会把
 * 已经推进的状态打回去，两套租约也不会互相误伤。
 */
public interface OfficialProjectionStore {

    Optional<OfficialProjectionTask> find(String officialKey);

    /** 批量回查（消费者合并后一次取最新结果）；返回顺序与入参一致，缺失的跳过。 */
    List<OfficialProjectionTask> findByKeys(Collection<String> officialKeys);

    Optional<OfficialProjectionTask> findByTaskId(String taskId);

    /**
     * 到期可处理的文档：
     * <ul>
     *   <li>PENDING 且 nextAttemptAt 为空/已到期；</li>
     *   <li>FAILED 且 retryable=true 且 nextAttemptAt 为空/已到期；</li>
     *   <li>PROJ_CLAIMED 且租约已过期（进程被杀后的接管入口）。</li>
     * </ul>
     */
    List<OfficialProjectionTask> findDue(long nowMs, int limit);

    /**
     * CAS 抢占：{@code PENDING} / 可重试的 {@code FAILED}，或租约已过期的 {@code PROJ_CLAIMED}，
     * 或被同一个 claimId 重复认领。成功时写入 state=PROJ_CLAIMED + claimId + leaseOwner + leaseUntil。
     *
     * <p><b>只读写投影字段</b>：发送资格（{@code sendClaimId/sendLeaseUntil/sendVersion/sendToken}）
     * 由 {@link #claimDispatch} 单独管理，本方法一个字都不碰 —— 通知器发消息不再影响投影器的认领，
     * 投影器认领也不再需要"接管 off-notifier-* 派发租约"这种兜底。
     */
    Claim claim(String officialKey, String taskId, long expectedVersion, String claimId,
                long leaseUntilMs, int maxAttempts, long nowMs);

    /**
     * 只占<b>发送资格</b>，绝不改投影状态机。
     *
     * <p>条件：{@code taskId} + {@code version} 必须与文档一致，且满足其一——
     * 状态仍是 {@code PENDING}、从未发过（{@code dispatchedAt} 为空）、
     * 上一手发送租约已过期、或就是自己（{@code sendClaimId == sendToken}，重入幂等）。
     * {@code PROJECTED} / {@code PROJ_QUARANTINED} 不在此列：它们已经没有同步义务，
     * 让发送者重新占用只会产生"已经投影完的消息又被发一遍"。
     *
     * <p>成功时只写 {@code sendClaimId/sendLeaseUntil/sendVersion/sendToken}，
     * <b>不改 {@code state}、不改 {@code claimId}、不改 {@code leaseUntil}</b>。
     *
     * @return true=拿到发送资格；false=任务已结束 / 版本已变 / 别人正在发
     */
    boolean claimDispatch(String officialKey, String taskId, long version, String sendToken, long leaseUntilMs,
                          long nowMs);

    /**
     * 回写发送回执：CAS 条件含 {@code sendClaimId == sendToken} 且 {@code sendVersion == version}。
     * 成功时只写 {@code dispatchedAt/mqMsgId/notifiedVersion} 并清空发送租约四个字段，
     * <b>不碰 state、不碰 claimId</b>（消费可能在回执之前已经投影完成，此时 state 必须保持 PROJECTED）。
     *
     * <p>版本已推进（期间上游改判）时返回 false 且<b>一个字段都不写</b>：
     * 旧回执代表的是旧版本已发出，写进新版本会把"新版还没发"掩盖成"已发过"。
     */
    boolean markDispatched(String officialKey, String taskId, long version, String sendToken, String mqMsgId,
                           long nowMs);

    /**
     * 发送失败时释放发送资格（CAS 同样校验 {@code sendToken} + {@code version}），
     * 只清 {@code sendClaimId/sendLeaseUntil/sendVersion/sendToken}，<b>不改 state</b>：
     * 下一轮扫描可以立刻重发，而文档的投影义务原封不动。
     */
    boolean releaseDispatch(String officialKey, String taskId, long version, String sendToken, long nowMs);

    /** 投影成功/409 且核实通过：state=PROJECTED，记录 esVersion/stale，清租约。 */
    boolean markProjected(String officialKey, String taskId, String claimId, long version,
                          Long commentId, Long esVersion, boolean stale, long nowMs);

    /**
     * 一次失败：attempts+1；不可重试或次数用尽 → FAILED（retryable 标记永久性），否则回 PENDING 并写 nextAttemptAt。
     * 返回 false 表示租约/版本已变（结果由别人负责），调用方不能再声称"已保留义务"。
     */
    boolean markFailedAttempt(String officialKey, String taskId, String claimId, long version,
                              int newAttempts, String error, boolean permanent, long nextAttemptAtMs, long nowMs);

    /** 409 核实不通过：隔离，避免自动覆盖另一个写入者的内容。 */
    boolean quarantine(String officialKey, String taskId, String claimId, long version,
                       String reason, long nowMs);

    /**
     * <b>历史兼容</b>：早期版本的发送回执写入（不带发送令牌），仅为仍在部署的旧通知器保留，
     * 新流程一律用 {@link #markDispatched}。只改 mqMsgId/dispatchedAt/notifiedVersion，
     * <b>不碰 state、不碰 version</b>（消费可能在回执之前已完成）。
     *
     * @deprecated 用 {@link #markDispatched}：旧入口无法校验发送令牌，也挡不住旧版本回执。
     */
    @Deprecated
    boolean recordDispatch(String officialKey, String taskId, long version, String mqMsgId, long nowMs);

    /**
     * 对账/人工补偿：CAS 重登最新版本任务（taskId + version 必须仍匹配），重置为 PENDING。
     * <b>只改状态，不写 ES</b>。返回 false 表示状态已推进（幂等：调用方需重读判断）。
     */
    boolean requeue(String officialKey, String expectedTaskId, long expectedVersion, String operator,
                    String reason, long nowMs);

    List<OfficialProjectionTask> browse(String datasetKey, String state, int limit);

    Map<String, Long> countByState(String datasetKey);

    /**
     * 范围计数：{@code datasetKey + sku + publish 窗口} 内的文档按状态分组。
     *
     * <p>为什么必须有范围版：全数据集计数会把「别的 SKU / 别的日期已经投影完」当成
     * 「本范围也齐了」，于是报告在当天一条都没有的情况下被判就绪。
     *
     * <p>默认实现退化为数据集级（只为让历史替身/第三方实现继续编译）；
     * 生产实现（Mongo）必须覆盖它，否则单品就绪又会退回粗粒度判定。
     *
     * @param sku        SKU；空表示全盘
     * @param fromEpochMs 起点（含），按业务时区换算；null 表示不限
     * @param toEpochMs   终点（不含）；null 表示不限
     */
    default Map<String, Long> countByState(String datasetKey, String sku, Long fromEpochMs, Long toEpochMs) {
        return countByState(datasetKey);
    }

    /** 抢占结论。 */
    enum Claim {
        /** 抢到了（含同一 claimId 续租）。 */
        CLAIMED,
        /** 别人持有有效租约，直接 ACK。 */
        HELD_BY_OTHER,
        /** 已经是 PROJECTED，无需处理。 */
        DONE,
        /** 文档的 taskId/version 已经变了（上游改判），本条通知作废，下一轮按新版本处理。 */
        VERSION_MOVED,
        /** 文档不存在（被清理）。 */
        NOT_FOUND,
        /** 当前状态不允许认领（例如 mapping 永久失败的 FAILED），等对账/人工重登。 */
        NOT_CLAIMABLE
    }
}
