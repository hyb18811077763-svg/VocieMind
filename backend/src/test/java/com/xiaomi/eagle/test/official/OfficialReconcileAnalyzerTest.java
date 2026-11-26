package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import com.xiaomi.eagle.official.reconcile.OfficialIndexSnapshot;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAnalyzer;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileFinding;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 六类分类：缺失 / 落后 / 同版异内容 / ES 超前 / 孤立 / 跨月重复。
 *
 * <p>一次造齐六类，用"每类恰好一条"来防止分类互相吞掉（比如版本落后被误判成同版异内容）。
 * 同版同摘要的健康文档必须<b>零</b>发现，否则对账会天天报噪声、没人再看。
 */
class OfficialReconcileAnalyzerTest {

    private final OfficialReconcileAnalyzer analyzer = new OfficialReconcileAnalyzer();
    private static final String IDX_NOV = "eagle-mvp-reviews-official-v2-sandbox-202611";
    private static final String IDX_DEC = "eagle-mvp-reviews-official-v2-sandbox-202612";

    private OfficialProjectionTask projected(String key, long commentId, long version, String hash) {
        return ProjectionFixtures.doc(key).state(OfficialProjectionStates.PROJECTED).commentId(commentId)
                .version(version).payloadHash(hash).build();
    }

    @Test
    @DisplayName("六类分类各自命中且互不重叠")
    void sixCategoriesAreClassifiedCorrectly() {
        List<OfficialProjectionTask> mongo = List.of(
                projected("k-ok", 1L, 1000L, "h1"),
                projected("k-missing", 2L, 1000L, "h2"),
                projected("k-lag", 3L, 2000L, "h3"),
                projected("k-diff", 4L, 1000L, "h4"),
                projected("k-ahead", 5L, 1000L, "h5"),
                projected("k-cross", 7L, 1000L, "h7"));

        List<OfficialIndexSnapshot.VersionedDoc> es = List.of(
                new OfficialIndexSnapshot.VersionedDoc(1L, IDX_NOV, 1000L, "h1", "k-ok", "ds:美妆:official", "2026-11-20"),
                new OfficialIndexSnapshot.VersionedDoc(3L, IDX_NOV, 1000L, "h3", "k-lag", "ds:美妆:official", "2026-11-20"),
                new OfficialIndexSnapshot.VersionedDoc(4L, IDX_NOV, 1000L, "theirs", "k-diff", "ds:美妆:official", "2026-11-20"),
                new OfficialIndexSnapshot.VersionedDoc(5L, IDX_NOV, 2000L, "h5", "k-ahead", "ds:美妆:official", "2026-11-20"),
                new OfficialIndexSnapshot.VersionedDoc(6L, IDX_NOV, 1000L, "h6", "k-orphan", "ds:美妆:official", "2026-11-20"),
                new OfficialIndexSnapshot.VersionedDoc(7L, IDX_NOV, 1000L, "h7", "k-cross", "ds:美妆:official", "2026-11-20"),
                new OfficialIndexSnapshot.VersionedDoc(7L, IDX_DEC, 1000L, "h7", "k-cross", "ds:美妆:official", "2026-12-01"));

        List<OfficialReconcileFinding> findings = analyzer.analyze(mongo, es);
        Map<OfficialReconcileFinding.Category, Long> counts = findings.stream()
                .collect(Collectors.groupingBy(OfficialReconcileFinding::category, Collectors.counting()));

        assertEquals(6, findings.size(), "应恰好 6 条发现（健康文档不产出）: "
                + findings.stream().map(f -> f.category() + ":" + f.officialKey()).toList());
        assertEquals(1L, counts.get(OfficialReconcileFinding.Category.MISSING_DOC));
        assertEquals(1L, counts.get(OfficialReconcileFinding.Category.VERSION_LAG));
        assertEquals(1L, counts.get(OfficialReconcileFinding.Category.SAME_VERSION_DIFF_CONTENT));
        assertEquals(1L, counts.get(OfficialReconcileFinding.Category.ES_AHEAD));
        assertEquals(1L, counts.get(OfficialReconcileFinding.Category.ORPHAN));
        assertEquals(1L, counts.get(OfficialReconcileFinding.Category.CROSS_MONTH_DUPLICATE));

        OfficialReconcileFinding cross = findings.stream()
                .filter(f -> f.category() == OfficialReconcileFinding.Category.CROSS_MONTH_DUPLICATE)
                .findFirst().orElseThrow();
        assertEquals(2, cross.indices().size(), "跨月重复要列出所有月份索引");
    }

    @Test
    @DisplayName("载体没落库（commentId 为空）算缺失，而不是悄悄放过")
    void missingCarrierIsMissingDoc() {
        OfficialProjectionTask task = ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED)
                .version(1000L).payloadHash("h1").build();
        List<OfficialReconcileFinding> findings = analyzer.analyze(List.of(task), List.of());
        assertEquals(1, findings.size());
        assertEquals(OfficialReconcileFinding.Category.MISSING_DOC, findings.get(0).category());
        assertTrue(findings.get(0).detail().contains("载体"));
    }

    @Test
    @DisplayName("分类的处置能力：只有前四类可重登，孤立/跨月必须人工")
    void requeueableCategories() {
        assertEquals(true, finding(OfficialReconcileFinding.Category.VERSION_LAG).requeueable());
        assertEquals(true, finding(OfficialReconcileFinding.Category.MISSING_DOC).requeueable());
        assertEquals(true, finding(OfficialReconcileFinding.Category.SAME_VERSION_DIFF_CONTENT).requeueable());
        assertEquals(true, finding(OfficialReconcileFinding.Category.ES_AHEAD).requeueable());
        assertEquals(false, finding(OfficialReconcileFinding.Category.ORPHAN).requeueable());
        assertEquals(false, finding(OfficialReconcileFinding.Category.CROSS_MONTH_DUPLICATE).requeueable());
    }

    private OfficialReconcileFinding finding(OfficialReconcileFinding.Category category) {
        return new OfficialReconcileFinding(category, "k", 1L, "t", 1L, 1L, List.of(), "d");
    }
}
