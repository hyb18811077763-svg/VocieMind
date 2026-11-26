package com.xiaomi.eagle.official.reconcile;

import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 六类分类器（纯函数）。
 *
 * <p>判定顺序有讲究：先按 docId 对齐，再比版本，最后比摘要。反过来的话
 * "ES 超前且内容不同"会同时命中两类，计数就不可信了。
 *
 * <p>跨月重复单独一轮：同一个 {@code _id} 出现在两个月份索引里，会命中两次、删一次漏一次，
 * 是最容易被忽略的一类（补投历史数据时天然会发生）。
 */
@Component
public class OfficialReconcileAnalyzer {

    public List<OfficialReconcileFinding> analyze(List<OfficialProjectionTask> mongoTasks,
                                                  List<OfficialIndexSnapshot.VersionedDoc> esDocs) {
        List<OfficialReconcileFinding> findings = new ArrayList<>();
        Map<Long, OfficialIndexSnapshot.VersionedDoc> byDocId = new HashMap<>();
        Map<String, List<OfficialIndexSnapshot.VersionedDoc>> byKey = new LinkedHashMap<>();
        for (OfficialIndexSnapshot.VersionedDoc doc : esDocs) {
            byDocId.putIfAbsent(doc.docId(), doc);
            byKey.computeIfAbsent(String.valueOf(doc.officialKey()), k -> new ArrayList<>()).add(doc);
        }
        Set<String> mongoKeys = new LinkedHashSet<>();

        for (OfficialProjectionTask task : mongoTasks) {
            mongoKeys.add(task.officialKey());
            Long commentId = task.commentId();
            if (commentId == null) {
                findings.add(new OfficialReconcileFinding(
                        OfficialReconcileFinding.Category.MISSING_DOC, task.officialKey(), null,
                        task.taskId(), task.version(), null, List.of(), "载体未落库（syncTask.commentId 为空）"));
                continue;
            }
            OfficialIndexSnapshot.VersionedDoc es = byDocId.get(commentId);
            if (es == null) {
                findings.add(new OfficialReconcileFinding(
                        OfficialReconcileFinding.Category.MISSING_DOC, task.officialKey(), commentId,
                        task.taskId(), task.version(), null, List.of(), "ES 中找不到 _id=" + commentId));
                continue;
            }
            if (es.version() < task.version()) {
                findings.add(new OfficialReconcileFinding(
                        OfficialReconcileFinding.Category.VERSION_LAG, task.officialKey(), commentId,
                        task.taskId(), task.version(), es.version(), List.of(es.index()),
                        "ES v" + es.version() + " < Mongo v" + task.version()));
                continue;
            }
            if (es.version() > task.version()) {
                findings.add(new OfficialReconcileFinding(
                        OfficialReconcileFinding.Category.ES_AHEAD, task.officialKey(), commentId,
                        task.taskId(), task.version(), es.version(), List.of(es.index()),
                        "ES v" + es.version() + " > Mongo v" + task.version()));
                continue;
            }
            if (!Objects.equals(es.digest(), task.payloadHash())) {
                findings.add(new OfficialReconcileFinding(
                        OfficialReconcileFinding.Category.SAME_VERSION_DIFF_CONTENT, task.officialKey(), commentId,
                        task.taskId(), task.version(), es.version(), List.of(es.index()),
                        "同版 v" + es.version() + " 摘要不同: es=" + es.digest() + " mongo=" + task.payloadHash()));
            }
        }

        for (Map.Entry<String, List<OfficialIndexSnapshot.VersionedDoc>> entry : byKey.entrySet()) {
            if (!mongoKeys.contains(entry.getKey())) {
                for (OfficialIndexSnapshot.VersionedDoc doc : entry.getValue()) {
                    findings.add(new OfficialReconcileFinding(
                            OfficialReconcileFinding.Category.ORPHAN, doc.officialKey(), doc.docId(), null,
                            null, doc.version(), List.of(doc.index()), "ES 有、Mongo 无对应文档"));
                }
            }
        }

        for (Map.Entry<Long, OfficialIndexSnapshot.VersionedDoc> entry : byDocId.entrySet()) {
            List<OfficialIndexSnapshot.VersionedDoc> all = byKey.values().stream()
                    .flatMap(List::stream)
                    .filter(d -> d.docId() == entry.getKey())
                    .toList();
            Set<String> indices = new LinkedHashSet<>();
            for (OfficialIndexSnapshot.VersionedDoc doc : all) {
                if (doc.index() != null && !doc.index().isBlank()) {
                    indices.add(doc.index());
                }
            }
            if (indices.size() > 1) {
                findings.add(new OfficialReconcileFinding(
                        OfficialReconcileFinding.Category.CROSS_MONTH_DUPLICATE, all.get(0).officialKey(),
                        entry.getKey(), null, null, entry.getValue().version(), List.copyOf(indices),
                        "同一 _id 出现在 " + indices.size() + " 个月度索引"));
            }
        }
        return findings;
    }
}
