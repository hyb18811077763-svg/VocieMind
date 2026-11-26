package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.OfficialDocStore;
import com.xiaomi.eagle.official.OfficialNlpDoc;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 内存版 {@link OfficialDocStore}：只实现"读/插/条件替换"三个原语，
 * 让接收策略（STALE / IDEMPOTENT / CONFLICT）走生产代码，而不需要连 Mongo。
 */
public class InMemoryOfficialDocStore implements OfficialDocStore {

    private final Map<String, OfficialNlpDoc> docs = new LinkedHashMap<>();
    private int insertCalls;
    private int replaceCalls;
    private int writes;

    @Override
    public Optional<OfficialNlpDoc> load(String officialKey) {
        return Optional.ofNullable(docs.get(officialKey));
    }

    @Override
    public boolean insert(OfficialNlpDoc doc) {
        insertCalls++;
        if (docs.containsKey(doc.officialKey())) {
            return false;
        }
        docs.put(doc.officialKey(), doc);
        writes++;
        return true;
    }

    @Override
    public boolean replaceIfOlderThan(OfficialNlpDoc doc, int versionThreshold) {
        replaceCalls++;
        OfficialNlpDoc existing = docs.get(doc.officialKey());
        if (existing == null || existing.resultVersion() >= versionThreshold) {
            return false;
        }
        docs.put(doc.officialKey(), doc);
        writes++;
        return true;
    }

    public int size() {
        return docs.size();
    }

    public OfficialNlpDoc get(String officialKey) {
        return docs.get(officialKey);
    }

    public int writes() {
        return writes;
    }

    public int insertCalls() {
        return insertCalls;
    }

    public int replaceCalls() {
        return replaceCalls;
    }
}
