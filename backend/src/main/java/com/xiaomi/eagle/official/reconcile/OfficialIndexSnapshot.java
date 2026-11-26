package com.xiaomi.eagle.official.reconcile;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * ES 侧只读快照（对账专用，<b>绝不写</b>）。
 *
 * <p>为什么把它抽成端口：六类分类逻辑必须是纯函数，能用离线替身把
 * "缺失 / 落后 / 同版异内容 / ES 超前 / 孤立 / 跨月重复"逐条造出来；
 * 真实实现只负责把 ES 的 _id/_version/_source 摊平成 {@link VersionedDoc}。
 */
public interface OfficialIndexSnapshot {

    Optional<VersionedDoc> find(String datasetKey, long docId) throws IOException;

    /** 某数据集下的官方文档（含 _index，用于跨月重复判定）。 */
    List<VersionedDoc> scan(String datasetKey, int limit) throws IOException;

    record VersionedDoc(long docId, String index, long version, String digest, String officialKey,
                        String datasetKey, String bizDate) {
    }
}
