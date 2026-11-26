package com.xiaomi.eagle.official;

import java.util.List;

/**
 * Mongo 文档的内存表示（{@code official_nlp_docs} 的一行）。
 *
 * <p>只放"正式结果 + 同步任务状态"，不放任何 MySQL 结构：Mongo 是正式结果唯一真源，
 * ES 是投影，载体行是给人看的明细（规格 C5）。
 *
 * <p>{@code syncVersion} 就是 ES 的 {@code external_gte} 版本，由
 * {@link OfficialDocWriter} 用 {@code max(now*1000, 已存+1)} 分配，保证同一文档上单调递增；
 * {@code commentId} 是载体 {@code fact_comment.id}，投影成功后才回填。
 */
public record OfficialNlpDoc(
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
        /** OK / PARTIAL / UNKNOWN：上游"没判定"必须能看出来，不能伪装成中性。 */
        String quality,
        Integer score,
        List<OfficialNlpDtos.TagItem> tags,
        int govVersion,
        int resultVersion,
        String payloadHash,
        String ingestBatchId,
        long syncVersion,
        String taskId,
        String state,
        Long commentId,
        String receivedAt,
        String updatedAt) {

    public static final String QUALITY_OK = "OK";
    public static final String QUALITY_PARTIAL = "PARTIAL";
    public static final String QUALITY_UNKNOWN = "UNKNOWN";

    public OfficialNlpDoc withSync(long newVersion, String newTaskId, String newState,
                                   String newIngestBatchId, Long newCommentId, String newUpdatedAt) {
        return new OfficialNlpDoc(officialKey, datasetKey, industry, source, sourceCommentId, platformCommentId,
                batchNo, sku, content, publishTime, publishEpochMs, bizDate, sentiment, sentimentLabel, quality,
                score, tags, govVersion, resultVersion, payloadHash, newIngestBatchId, newVersion, newTaskId,
                newState, newCommentId, receivedAt, newUpdatedAt);
    }

    public OfficialNlpDoc withCommentId(Long newCommentId) {
        return withSync(syncVersion, taskId, state, ingestBatchId, newCommentId, updatedAt);
    }
}
