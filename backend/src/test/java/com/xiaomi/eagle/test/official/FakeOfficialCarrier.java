package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialCarrierPort;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 内存载体（id 从 1000 起单调递增；可指定冲突与故障）。 */
public class FakeOfficialCarrier implements OfficialCarrierPort {

    private final Map<String, Long> ids = new HashMap<>();
    private final Set<String> conflicts = new HashSet<>();
    private final Set<String> failures = new HashSet<>();
    private long next = 1000L;
    public final List<String> ensured = new ArrayList<>();

    public void conflict(String officialKey) {
        conflicts.add(officialKey);
    }

    public void fail(String officialKey) {
        failures.add(officialKey);
    }

    public void preassign(String platformCommentId, long id) {
        ids.put(platformCommentId, id);
    }

    @Override
    public synchronized long ensure(OfficialProjectionTask task) {
        ensured.add(task.officialKey());
        if (conflicts.contains(task.officialKey())) {
            throw new CarrierConflict("platformCommentId=" + task.platformCommentId() + " 已属于引擎 excel-import");
        }
        if (failures.contains(task.officialKey())) {
            throw new IllegalStateException("载体库不可用");
        }
        return ids.computeIfAbsent(task.platformCommentId(), k -> next++);
    }
}
