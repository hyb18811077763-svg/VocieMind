package com.xiaomi.eagle.query;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;

/**
 * 查询内核与 ES 之间的最小端口。
 *
 * <p>为什么不直接用 {@code ReviewIndexGateway}：它的写入口写死了单索引与
 * {@code external_gte}，而 L6 要的是「多个月度索引拼一个请求 + PIT 深分页」。
 * 这里只定义读语义，实现共享同一个 {@code RestClient} Bean（连接池不翻倍）。
 *
 * <p>为什么把 DSL 组装留在 {@link QueryService}：读口径（datasetKey/sku/平台/左闭右开区间）
 * 必须只有一份，端口只负责「发出去、把响应原样带回来」。
 */
public interface QuerySearchPort {

    /** {@code POST /{targets 逗号拼接}/_search}，响应原样返回（调用方负责判 timed_out/_shards）。 */
    JsonNode search(List<String> targets, JsonNode body) throws IOException;

    /** 物理索引是否存在（月度路由的前置检查）。 */
    boolean indexExists(String index) throws IOException;

    /** 打开 PIT（深分页用）；返回 PIT id。 */
    String openPit(List<String> targets, String keepAlive) throws IOException;

    /** 关闭 PIT。必须幂等：已过期/不存在不抛异常，否则会在 finally 里覆盖真实错误。 */
    void closePit(String pitId) throws IOException;

    /** 按文档 id 取 _source（证据回查的默认实现）。 */
    JsonNode getDocument(String target, String id) throws IOException;
}
