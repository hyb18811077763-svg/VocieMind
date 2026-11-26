package com.xiaomi.eagle.official.projection;

import java.util.Map;

/**
 * 一条待写 ES 的官方文档。
 *
 * <p>{@code docId} 固定等于载体 {@code fact_comment.id}（规格 C1：详情/日报/证据 ID 全依赖它）；
 * {@code index} 是按 publishTime（Asia/Shanghai）算出的月度物理索引；
 * {@code digest} 是内容摘要（= Mongo 的 payloadHash），用于 409 时核实"同版同内容"。
 */
public record OfficialEsDoc(long docId, String index, long version, String digest, Map<String, Object> source) {
}
