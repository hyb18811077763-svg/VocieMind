package com.xiaomi.eagle.collect.contract;

import java.util.List;

/**
 * 结果消息（Topic {@code voicemind-crawl-result}）。
 *
 * <p>必填：{@code schemaVersion, eventId, batchId, taskId, status, collectedAt}。
 * 成功时携带记录或归档交接引用；失败时携带结构化原因。
 * 大结果分片时附 {@code chunkIndex / chunkTotal}，老板收齐所有分片后才确认任务成功。
 *
 * @param resultKey  稳定结果标识（一次员工执行一个），与 taskId 一起构成去重键
 * @param chunkIndex 分片序号，从 1 开始
 * @param chunkTotal 分片总数
 * @param archiveRef 可选：员工侧已落盘的归档交接引用（本实现在消息内直接携带记录，暂无外部引用）
 */
public record CollectResultMessage(int schemaVersion,
                                   String eventId,
                                   long batchId,
                                   long taskId,
                                   String status,
                                   String collectedAt,
                                   String resultKey,
                                   int chunkIndex,
                                   int chunkTotal,
                                   String source,
                                   ResultProduct product,
                                   List<ResultComment> comments,
                                   ResultFailure failure,
                                   String archiveRef,
                                   Integer executionVersion) {

    /** 旧消息没有版本：按第 1 版处理，与任务消息同一口径。 */
    public CollectResultMessage {
        if (executionVersion == null || executionVersion < 1) {
            executionVersion = 1;
        }
    }

    /** 升级前的调用方没有版本参数：统一按第 1 版。 */
    public CollectResultMessage(int schemaVersion, String eventId, long batchId, long taskId, String status,
                                String collectedAt, String resultKey, int chunkIndex, int chunkTotal,
                                String source, ResultProduct product, List<ResultComment> comments,
                                ResultFailure failure, String archiveRef) {
        this(schemaVersion, eventId, batchId, taskId, status, collectedAt, resultKey, chunkIndex, chunkTotal,
                source, product, comments, failure, archiveRef, 1);
    }

    /** 原始商品载荷；来源商品 ID 只做追溯，不覆盖标准 SKU。 */
    public record ResultProduct(String sourceProductId,
                                String title,
                                String payload) {
    }

    /** 原始评论载荷，字段与现有 {@code RawComment} 对齐。 */
    public record ResultComment(String sourceCommentId,
                                String content,
                                String publishTime,
                                Integer score) {
    }

    /** 结构化失败原因。 */
    public record ResultFailure(String code, String message) {
    }
}
