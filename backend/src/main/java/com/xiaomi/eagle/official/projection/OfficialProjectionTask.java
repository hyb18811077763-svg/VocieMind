package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.official.OfficialNlpDtos;
import lombok.Builder;

import java.util.List;

/**
 * Mongo 文档 {@code official_nlp_docs} 的投影视图：正式结果 + 文档内 syncTask。
 *
 * <p>为什么不复用 {@code OfficialNlpDoc}：那个 record 是"接收侧只读契约"，
 * 不含 attempts / 租约 / 回执这些投影状态；把状态硬塞进去会让 5A 的写入路径
 * 跟着改（本轮禁止）。这里只做"读出来、用完即弃"的投影，字段一一对应 Mongo 文档。
 */
public record OfficialProjectionTask(
        String officialKey,
        String datasetKey,
        String industry,
        String source,
        String sourceCommentId,
        String platformCommentId,
        String batchNo,
        String sku,
        String content,
        String publishTime,
        long publishEpochMs,
        String bizDate,
        int sentiment,
        String sentimentLabel,
        String quality,
        Integer score,
        List<OfficialNlpDtos.TagItem> tags,
        int govVersion,
        int resultVersion,
        String payloadHash,
        String ingestBatchId,
        String updatedAt,
        SyncTask task) {

    /**
     * 文档内 syncTask 状态机（字段名与 Mongo 一致，便于直接 $set）。
     *
     * <p><b>两套租约互不干扰</b>（真机踩过的坑：通知器把文档置成 PROJECTED 之外的
     * PROJ_CLAIMED 后，投影器只能靠"接管 off-notifier-* 租约"的兜底才不至于丢消息）：
     * <ul>
     *   <li>发送资格：{@code sendClaimId} / {@code sendLeaseUntil} / {@code sendVersion} / {@code sendToken}
     *       只回答"这条任务现在由哪个通知实例在发"，与投影状态机完全无关；</li>
     *   <li>投影资格：{@code state} / {@code claimId} / {@code leaseUntil} 只由投影器读写，
     *       通知器一个字都不动。</li>
     * </ul>
     * 回执字段 {@code dispatchedAt} / {@code mqMsgId} 继续沿用（对账/排障按它们看"发过没发过"）。
     *
     * @param sendClaimId   发送资格持有者（形如 off-notifier-x:abcd1234），与投影 claimId 无关
     * @param sendLeaseUntil 发送租约到期时间；过期即可被另一个通知实例重新占用
     * @param sendVersion   发送租约对应的任务版本：回执必须带同一版本才允许落库
     * @param sendToken     发送令牌（与 sendClaimId 同值，单独留字段便于日志/回执校验直接引用）
     */
    @Builder(toBuilder = true)
    public record SyncTask(
            String taskId,
            String state,
            long version,
            Long commentId,
            int attempts,
            String lastError,
            Long nextAttemptAt,
            String leaseOwner,
            Long leaseUntil,
            String claimId,
            Long projectedAt,
            Long esVersion,
            boolean stale,
            String mqMsgId,
            Long dispatchedAt,
            boolean retryable,
            String sendClaimId,
            Long sendLeaseUntil,
            Long sendVersion,
            String sendToken) {

        /** 发送租约是否仍被别人有效持有（{@code nowMs} 之前到期即视为可抢）。 */
        public boolean sendLeaseActive(long nowMs) {
            return sendLeaseUntil != null && sendLeaseUntil > nowMs;
        }
    }

    public String state() {
        return task == null ? null : task.state();
    }

    public String taskId() {
        return task == null ? null : task.taskId();
    }

    public long version() {
        return task == null ? 0L : task.version();
    }

    public Long commentId() {
        return task == null ? null : task.commentId();
    }

    public OfficialProjectionTask withTask(SyncTask next) {
        return new OfficialProjectionTask(officialKey, datasetKey, industry, source, sourceCommentId,
                platformCommentId, batchNo, sku, content, publishTime, publishEpochMs, bizDate, sentiment,
                sentimentLabel, quality, score, tags, govVersion, resultVersion, payloadHash, ingestBatchId,
                updatedAt, next);
    }
}
