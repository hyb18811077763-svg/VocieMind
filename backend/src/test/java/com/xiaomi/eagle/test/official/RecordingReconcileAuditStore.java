package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.reconcile.OfficialReconcileAuditStore;

import java.util.ArrayList;
import java.util.List;

/** 记录型审计（内存）。 */
public class RecordingReconcileAuditStore implements OfficialReconcileAuditStore {

    public final List<Entry> entries = new ArrayList<>();
    /** 模拟 MySQL 审计表不可达（就绪检查必须归为 STORE_UNAVAILABLE，不当作 0 条差异）。 */
    public boolean failReads;

    @Override
    public void record(Entry entry) {
        entries.add(entry);
    }

    @Override
    public List<Entry> recent(String datasetKey, int limit) {
        if (failReads) {
            throw new IllegalStateException("模拟对账审计读取失败");
        }
        List<Entry> out = new ArrayList<>();
        for (int i = entries.size() - 1; i >= 0 && out.size() < limit; i--) {
            Entry e = entries.get(i);
            if (datasetKey == null || datasetKey.equals(e.datasetKey())) {
                out.add(e);
            }
        }
        return out;
    }
}
