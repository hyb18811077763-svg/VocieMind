package com.xiaomi.eagle.official;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/** open-api 契约（record）。字段名与规格 §3.3 对齐，不额外引入 DTO 注解。 */
public final class OfficialNlpDtos {

    private OfficialNlpDtos() {
    }

    /** 一批正式结果。ingestBatchId 是幂等键，重投必须复用同一个值。 */
    public record BatchRequest(String ingestBatchId, String source, Integer govVersion, Integer resultVersion,
                               List<Item> results) {
    }

    /**
     * 单条结果。sentiment 与 sentimentLabel 必须自洽（好评=1 / 中评=0 / 差评=-1）；
     * UNKNOWN / PARTIAL 表示上游"没判定"，合法但要按"未判定"落库，不能当好评或差评。
     */
    public record Item(String sourceCommentId, String platformCommentId, String content, String sku,
                       String publishTime, Integer score, String sentimentLabel, Integer sentiment,
                       List<TagItem> tags) {
    }

    public record TagItem(String name, Integer level, String polarity, String path) {
    }

    /** 逐条接收结论。 */
    public record ItemResult(int index, String sourceCommentId, String officialKey, String taskId,
                             int resultVersion, String outcome, String reason) {
    }

    /** 批次接收结果：accepted=OK 条数，updated=OK 中覆盖旧版本的条数，duplicated=幂等条数。 */
    public record IngestResult(String ingestBatchId, String datasetKey, String batchState, int total,
                               int accepted, int updated, int duplicated, int stale, int conflicted,
                               int rejected, int members, List<String> errors, List<ItemResult> items) {
    }

    /** 批次台账视图（运维/上游联调查询用）。 */
    public record BatchView(String ingestBatchId, String datasetKey, String state, int total, int accepted,
                            int updated, int duplicated, int stale, int conflicted, int rejected,
                            String requestHash, LocalDateTime receivedAt, LocalDateTime finishedAt,
                            String message, int resumes, List<ItemResult> items) {
    }
}
