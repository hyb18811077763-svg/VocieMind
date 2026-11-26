package com.xiaomi.eagle.official.projection;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * ES 写入端口。
 *
 * <p>为什么不复用 {@code ReviewIndexGateway}：它把物理索引与 {@code external_gte} 写死，
 * 且旧索引的 mapping 是 {@code dynamic:strict} 又不含官方字段——往里写官方文档必然 400。
 * 本轮只允许新增通道：官方写入器自己拿 RestClient，写"月度 v2 索引 + 新字段"，
 * 旧索引与旧写入器行为一字不改。
 */
public interface OfficialEsSink {

    /** 逐条返回 _bulk 结果；整体 IO 异常表示"这批没结论"，由调用方按可重试处理。 */
    BulkResult bulk(List<OfficialEsDoc> docs) throws IOException;

    /** 409 核实：按 _id + datasetKey 取已有文档的版本与摘要；不存在返回 empty（不能当成功）。 */
    Optional<Existing> existing(long docId, String datasetKey) throws IOException;

    /** 建索引（不存在才建）并确保读别名包含它；幂等。 */
    void ensureIndex(String index) throws IOException;

    record Item(long docId, int status, String errorType, String errorMessage) {
    }

    record BulkResult(List<Item> items, long tookMs) {
    }

    record Existing(long version, String digest, String index, String datasetKey) {
    }
}
