package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.reconcile.OfficialIndexSnapshot;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 内存 ES 快照（对账只读）。 */
public class FakeOfficialIndexSnapshot implements OfficialIndexSnapshot {

    public final List<VersionedDoc> docs = new ArrayList<>();
    public boolean fail;

    public FakeOfficialIndexSnapshot add(long docId, long version, String digest, String officialKey, String index) {
        docs.add(new VersionedDoc(docId, index, version, digest, officialKey, "ds:美妆:official", "2026-11-20"));
        return this;
    }

    @Override
    public Optional<VersionedDoc> find(String datasetKey, long docId) throws IOException {
        if (fail) {
            throw new IOException("模拟 ES 不可读");
        }
        return docs.stream().filter(d -> d.docId() == docId).findFirst();
    }

    @Override
    public List<VersionedDoc> scan(String datasetKey, int limit) throws IOException {
        if (fail) {
            throw new IOException("模拟 ES 不可读");
        }
        return List.copyOf(docs);
    }
}
