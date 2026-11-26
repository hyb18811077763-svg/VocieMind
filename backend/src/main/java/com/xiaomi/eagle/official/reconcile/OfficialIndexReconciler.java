package com.xiaomi.eagle.official.reconcile;

import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * 月度双向巡检 + 可重试补偿。
 *
 * <p>三条底线：
 * <ol>
 *   <li><b>只读 ES</b>：巡检只发 _search；补偿只改 Mongo 的 syncTask 状态（重登），
 *       真正写 ES 的永远是投影器（同一套 409/版本语义）；</li>
 *   <li><b>CAS 重登</b>：补偿带 taskId + version，版本在巡检之后又变了就放弃——绝不把旧版本重登；</li>
 *   <li><b>留审计</b>：每次巡检的每条 finding、每次重登、每次跳过都落库，带 operator/reason/复验结果。</li>
 * </ol>
 *
 * <p>断言的是"PROJECTED 的承诺"：只巡检 state=PROJECTED 的文档。
 * 还在 PENDING/FAILED 的文档不需要对账——它们的义务本来就没完成，由扫描器负责。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialIndexReconciler {

    private final OfficialProjectionProperties properties;
    private final OfficialProjectionStore store;
    private final OfficialIndexSnapshot snapshot;
    private final OfficialReconcileAnalyzer analyzer;
    private final OfficialReconcileAuditStore audit;
    private final LongSupplier clock;

    @Autowired
    public OfficialIndexReconciler(OfficialProjectionProperties properties, OfficialProjectionStore store,
                                   OfficialIndexSnapshot snapshot, OfficialReconcileAnalyzer analyzer,
                                   OfficialReconcileAuditStore audit) {
        this(properties, store, snapshot, analyzer, audit, System::currentTimeMillis);
    }

    public OfficialIndexReconciler(OfficialProjectionProperties properties, OfficialProjectionStore store,
                                   OfficialIndexSnapshot snapshot, OfficialReconcileAnalyzer analyzer,
                                   OfficialReconcileAuditStore audit, LongSupplier clock) {
        this.properties = properties;
        this.store = store;
        this.snapshot = snapshot;
        this.analyzer = analyzer;
        this.audit = audit;
        this.clock = clock;
    }

    /** 巡检 + （可选）自动重登。 */
    public Report run(String datasetKey) {
        return run(datasetKey, properties.isReconcileAutoCompensate(), "system:reconcile");
    }

    public Report run(String datasetKey, boolean compensate, String operator) {
        int limit = Math.max(1, properties.getReconcileLimit());
        List<OfficialProjectionTask> mongo = store.browse(datasetKey, OfficialProjectionStates.PROJECTED, limit);
        List<OfficialIndexSnapshot.VersionedDoc> es;
        try {
            es = snapshot.scan(datasetKey, limit);
        } catch (IOException | RuntimeException e) {
            // 查不到 ≠ 零条：宁可这轮不判，也不能把整月判成缺失再全量重投
            log.warn("对账读取 ES 失败 dataset={}: {}", datasetKey, e.getMessage());
            return new Report(LocalDateTime.now(OfficialTimes.ZONE), datasetKey, List.of(), Map.of(), 0,
                    List.of("ES 不可读: " + e.getMessage()));
        }
        List<OfficialReconcileFinding> findings = analyzer.analyze(mongo, es);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (OfficialReconcileFinding f : findings) {
            counts.merge(f.category().label(), 1, Integer::sum);
            audit.record(new OfficialReconcileAuditStore.Entry(null, datasetKey, f.officialKey(), f.docId(),
                    f.category().name(), f.mongoTaskId(), f.mongoVersion(), f.esVersion(), "SCAN", operator,
                    "月度巡检", findings.isEmpty() ? "OK" : "FOUND", f.detail(), LocalDateTime.now(OfficialTimes.ZONE)));
        }
        int requeued = compensate ? compensate(findings, operator, "月度巡检自动重登", true).requeued() : 0;
        log.info("对账完成 dataset={} mongo={} es={} findings={} counts={} requeued={}",
                datasetKey, mongo.size(), es.size(), findings.size(), counts, requeued);
        return new Report(LocalDateTime.now(OfficialTimes.ZONE), datasetKey, findings, counts, requeued, List.of());
    }

    /**
     * 补偿：只重登（state=PENDING, attempts=0），不动 ES、不动版本。
     * 孤立/跨月重复不可重登——那需要人工判断"该删哪个月份"，自动删会丢数据。
     */
    public Compensation compensate(List<OfficialReconcileFinding> findings, String operator, String reason,
                                   boolean auto) {
        long now = clock.getAsLong();
        int requeued = 0;
        int skipped = 0;
        List<String> details = new ArrayList<>();
        for (OfficialReconcileFinding finding : findings) {
            if (!finding.requeueable() || finding.mongoTaskId() == null) {
                skipped++;
                audit.record(new OfficialReconcileAuditStore.Entry(null, null, finding.officialKey(),
                        finding.docId(), finding.category().name(), finding.mongoTaskId(),
                        finding.mongoVersion(), finding.esVersion(), "SKIP", operator, reason, "SKIPPED",
                        "不可自动重登（需人工确认）: " + finding.detail(),
                        LocalDateTime.now(OfficialTimes.ZONE)));
                continue;
            }
            boolean ok;
            try {
                ok = store.requeue(finding.officialKey(), finding.mongoTaskId(), finding.mongoVersion(),
                        operator, reason, now);
            } catch (RuntimeException e) {
                detail(finding, details, "重登异常: " + e.getMessage());
                audit.record(new OfficialReconcileAuditStore.Entry(null, null, finding.officialKey(),
                        finding.docId(), finding.category().name(), finding.mongoTaskId(),
                        finding.mongoVersion(), finding.esVersion(), "REQUEUE", operator, reason, "ERROR",
                        e.getMessage(), LocalDateTime.now(OfficialTimes.ZONE)));
                continue;
            }
            String stateAfter = store.find(finding.officialKey())
                    .map(OfficialProjectionTask::state).orElse("MISSING");
            if (ok) {
                requeued++;
                audit.record(new OfficialReconcileAuditStore.Entry(null, null, finding.officialKey(),
                        finding.docId(), finding.category().name(), finding.mongoTaskId(),
                        finding.mongoVersion(), finding.esVersion(), "REQUEUE", operator, reason, "REQUEUED",
                        "重登后 state=" + stateAfter + (auto ? "（自动）" : "（人工）"),
                        LocalDateTime.now(OfficialTimes.ZONE)));
            } else {
                skipped++;
                audit.record(new OfficialReconcileAuditStore.Entry(null, null, finding.officialKey(),
                        finding.docId(), finding.category().name(), finding.mongoTaskId(),
                        finding.mongoVersion(), finding.esVersion(), "REQUEUE", operator, reason,
                        "CAS_MISMATCH", "版本/任务已变化，放弃重登；当前 state=" + stateAfter,
                        LocalDateTime.now(OfficialTimes.ZONE)));
            }
            detail(finding, details, (ok ? "REQUEUED" : "CAS_MISMATCH") + " " + finding.category().label());
        }
        return new Compensation(requeued, skipped, List.copyOf(details));
    }

    private void detail(OfficialReconcileFinding finding, List<String> details, String text) {
        details.add(finding.officialKey() + " " + finding.category().name() + " " + text);
    }

    /** 单次巡检结论。 */
    public record Report(LocalDateTime at, String datasetKey, List<OfficialReconcileFinding> findings,
                         Map<String, Integer> counts, int requeued, List<String> errors) {
    }

    public record Compensation(int requeued, int skipped, List<String> details) {
    }
}
