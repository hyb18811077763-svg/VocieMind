package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialEsDoc;
import com.xiaomi.eagle.official.projection.OfficialEsSink;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 内存版 ES（模拟 {@code version_type=external} 的严格语义）。
 *
 * <p>关键：同版本重写返回 409（不是覆盖），这正是"重复投递无害但必须核实"的来源；
 * 只有版本更高才写成功。逐条返回 items，用来驱动"只重试失败项"。
 */
public class FakeOfficialEsSink implements OfficialEsSink {

    public record Stored(long version, String digest, String index) {
    }

    /** docId → 已写入的版本/摘要。 */
    public final Map<Long, Stored> stored = new LinkedHashMap<>();
    /** 每次 _bulk 实际提交的 docId 列表（按顺序）。 */
    public final List<List<Long>> bulkCalls = new ArrayList<>();
    /** 第一次返回 503、第二次成功的 docId。 */
    public final Set<Long> transientOnce = new HashSet<>();

    /** 模拟"文档已删、墓碑版本更高"：首次写入必 409，核实却读不到文档。 */
    public final Set<Long> conflictOnceWithoutDoc = new HashSet<>();
    /** docId → 400 错误类型（不可重试）。 */
    public final Map<Long, String> permanentError = new HashMap<>();
    /** 每次 bulk 的完整文档（用于断言月份索引与字段）。 */
    public final List<OfficialEsDoc> submitted = new ArrayList<>();
    public final Set<String> ensuredIndices = new HashSet<>();

    public boolean ioFailure;
    public int existingCalls;
    public int bulkCallsCount;

    public void seed(long docId, long version, String digest, String index) {
        stored.put(docId, new Stored(version, digest, index));
    }

    @Override
    public void ensureIndex(String index) {
        ensuredIndices.add(index);
    }

    @Override
    public BulkResult bulk(List<OfficialEsDoc> docs) throws IOException {
        bulkCallsCount++;
        bulkCalls.add(docs.stream().map(OfficialEsDoc::docId).toList());
        submitted.addAll(docs);
        if (ioFailure) {
            throw new IOException("模拟 ES 不可用");
        }
        List<Item> items = new ArrayList<>();
        for (OfficialEsDoc doc : docs) {
            if (permanentError.containsKey(doc.docId())) {
                items.add(new Item(doc.docId(), 400, permanentError.get(doc.docId()),
                        "failed to parse field [content] / strict mapping"));
                continue;
            }
            if (transientOnce.remove(doc.docId())) {
                items.add(new Item(doc.docId(), 503, "unavailable_shards_exception", "primary shard not active"));
                continue;
            }
            if (conflictOnceWithoutDoc.remove(doc.docId())) {
                items.add(new Item(doc.docId(), 409, "version_conflict_engine_exception",
                        "current version [tombstone]"));
                continue;
            }
            Stored existing = stored.get(doc.docId());
            if (existing != null && existing.version() >= doc.version()) {
                items.add(new Item(doc.docId(), 409, "version_conflict_engine_exception",
                        "current version [" + existing.version() + "]"));
                continue;
            }
            stored.put(doc.docId(), new Stored(doc.version(), doc.digest(), doc.index()));
            items.add(new Item(doc.docId(), 201, null, null));
        }
        return new BulkResult(items, 3L);
    }

    @Override
    public Optional<Existing> existing(long docId, String datasetKey) {
        existingCalls++;
        return Optional.ofNullable(stored.get(docId))
                .map(s -> new Existing(s.version(), s.digest(), s.index(), datasetKey));
    }
}
