package com.xiaomi.eagle.official.projection;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 官方结果投影器：认领 → 载体 → 组装 → Bulk → 逐项判定 → 回写状态。
 *
 * <p>五条不变式：
 * <ol>
 *   <li><b>以 Mongo 为准，不以通知为准</b>：通知只提供 commentKey；真值永远是回查到的
 *       文档（所以"通知 v2、Mongo 已 v3"时投影的是 v3，乱序天然无害）；</li>
 *   <li><b>同一时刻只有一个 claimId 能写</b>：CAS + 租约（{@link OfficialProjectionStore#claim}）；</li>
 *   <li><b>逐项判定</b>：_bulk 是 200 + per-item，绝不把"整批成功"当结论；
 *       重试也只重试失败的那些文档；</li>
 *   <li><b>409 必须核实</b>：同版同摘要才算成功，同版异内容一律隔离；</li>
 *   <li><b>先写 ES 再改状态</b>：先改状态再写 ES 会产生"以为写了、其实没写"的不可恢复态。</li>
 * </ol>
 *
 * <p>不在数据库事务里做 HTTP（与 {@code ReviewSyncService} 的既有原则一致）。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialIndexProjector {

    private final OfficialProjectionProperties properties;
    private final OfficialProjectionStore store;
    private final OfficialCarrierPort carrier;
    private final OfficialEsSink sink;
    private final OfficialEsDocumentMapper mapper;
    private final LongSupplier clock;
    private final String instanceId;

    @Autowired
    public OfficialIndexProjector(OfficialProjectionProperties properties, OfficialProjectionStore store,
                                  OfficialCarrierPort carrier, OfficialEsSink sink,
                                  OfficialEsDocumentMapper mapper) {
        this(properties, store, carrier, sink, mapper, System::currentTimeMillis);
    }

    /** 供单测注入可控时钟（退避时间必须可断言，不能靠 sleep）。 */
    public OfficialIndexProjector(OfficialProjectionProperties properties, OfficialProjectionStore store,
                                  OfficialCarrierPort carrier, OfficialEsSink sink,
                                  OfficialEsDocumentMapper mapper, LongSupplier clock) {
        this.properties = properties;
        this.store = store;
        this.carrier = carrier;
        this.sink = sink;
        this.mapper = mapper;
        this.clock = clock;
        this.instanceId = "off-" + Integer.toHexString(System.identityHashCode(this));
    }

    /** 通知入口：入参是 commentKey（officialKey）列表，重复与乱序由本方法统一收敛。 */
    public OfficialProjectionReport projectKeys(Collection<String> officialKeys) {
        long now = clock.getAsLong();
        String claimId = instanceId + ":" + UUID.randomUUID().toString().substring(0, 8);
        List<String> keys = officialKeys.stream()
                .filter(Objects::nonNull)
                .distinct()
                .limit(Math.max(1, properties.getProjectionBatchSize()))
                .toList();
        List<OfficialProjectionReport.Item> items = new ArrayList<>();
        if (keys.isEmpty()) {
            return new OfficialProjectionReport(claimId, List.of());
        }

        List<OfficialProjectionTask> ready = new ArrayList<>();
        List<OfficialProjectionTask> loaded = store.findByKeys(keys);
        java.util.Set<String> found = new java.util.HashSet<>();
        for (OfficialProjectionTask task : loaded) {
            found.add(task.officialKey());
        }
        for (String key : keys) {
            if (!found.contains(key)) {
                // 文档不存在也要留下结论：否则 ACK 时无法区分"没有义务"和"漏查"
                items.add(new OfficialProjectionReport.Item(key, null, 0L,
                        OfficialProjectionReport.Outcome.NOT_FOUND, "Mongo 中不存在该 officialKey"));
            }
        }
        for (OfficialProjectionTask task : loaded) {
            if (task.task() == null) {
                items.add(item(task, OfficialProjectionReport.Outcome.NOT_FOUND, "文档缺 syncTask"));
                continue;
            }
            if (OfficialProjectionStates.isProjected(task.state())) {
                items.add(item(task, OfficialProjectionReport.Outcome.SKIPPED_DONE, "已投影"));
                continue;
            }
            claim(task, claimId, now, items, ready);
        }

        List<Carried> carried = new ArrayList<>();
        for (OfficialProjectionTask task : ready) {
            try {
                carried.add(new Carried(task, carrier.ensure(task)));
            } catch (OfficialCarrierPort.CarrierConflict e) {
                items.add(quarantine(task, claimId, e.getMessage(), now));
            } catch (RuntimeException e) {
                log.warn("official 载体写入失败 key={}: {}", task.officialKey(), e.getMessage());
                items.add(recordFailure(task, claimId, "载体写入失败: " + e.getMessage(), false, now));
            }
        }

        LinkedHashMap<Long, Prepared> pending = new LinkedHashMap<>();
        for (Carried c : carried) {
            try {
                OfficialEsDoc doc = mapper.toDoc(c.task, c.commentId);
                Prepared previous = pending.get(doc.docId());
                // 同一 commentId 只能有一个文档；理论上不会出现，防御性保留版本更高者
                if (previous == null || previous.doc().version() <= doc.version()) {
                    pending.put(doc.docId(), new Prepared(c.task, doc));
                }
            } catch (RuntimeException e) {
                items.add(recordFailure(c.task, claimId, "组装 ES 文档失败: " + e.getMessage(), false, now));
            }
        }

        projectDocs(pending, claimId, now, items);
        OfficialProjectionReport report = new OfficialProjectionReport(claimId, List.copyOf(items));
        log.info("official 投影 claim={} keys={} items={} projected={} stale={} retry={} failed={} quarantined={} settled={}",
                claimId, keys.size(), report.total(),
                report.count(OfficialProjectionReport.Outcome.PROJECTED),
                report.count(OfficialProjectionReport.Outcome.STALE_ACCEPTED),
                report.count(OfficialProjectionReport.Outcome.RETRY_SCHEDULED),
                report.count(OfficialProjectionReport.Outcome.FAILED_RETAINED),
                report.count(OfficialProjectionReport.Outcome.QUARANTINED),
                report.allSettled());
        return report;
    }

    /** 单条投影（人工补偿/排障用）。 */
    public OfficialProjectionReport.Item projectOne(String officialKey) {
        OfficialProjectionReport report = projectKeys(List.of(officialKey));
        return report.items().isEmpty()
                ? new OfficialProjectionReport.Item(officialKey, null, 0L,
                        OfficialProjectionReport.Outcome.NOT_FOUND, "无结果")
                : report.items().get(0);
    }

    private void claim(OfficialProjectionTask task, String claimId, long now,
                       List<OfficialProjectionReport.Item> items, List<OfficialProjectionTask> ready) {
        OfficialProjectionStore.Claim result;
        try {
            result = store.claim(task.officialKey(), task.taskId(), task.version(), claimId,
                    now + properties.leaseMs(), properties.getMaxAttempts(), now);
        } catch (RuntimeException e) {
            items.add(item(task, OfficialProjectionReport.Outcome.STATE_UNRECORDED,
                    "认领异常: " + e.getMessage()));
            return;
        }
        switch (result) {
            case CLAIMED -> ready.add(claimable(task, claimId, now));
            case DONE -> items.add(item(task, OfficialProjectionReport.Outcome.SKIPPED_DONE, "已投影"));
            case HELD_BY_OTHER -> items.add(item(task, OfficialProjectionReport.Outcome.SKIPPED_LOCKED,
                    "租约由他人持有"));
            case VERSION_MOVED -> items.add(item(task, OfficialProjectionReport.Outcome.VERSION_MOVED,
                    "通知版本低于 Mongo 当前版本，交由新版通知处理"));
            case NOT_CLAIMABLE -> items.add(item(task, OfficialProjectionReport.Outcome.FAILED_RETAINED,
                    "当前状态不可认领（需对账/人工重登）"));
            default -> items.add(item(task, OfficialProjectionReport.Outcome.NOT_FOUND, "文档不存在"));
        }
    }

    /** 认领成功后本地刷新 attempts/claimId，后续写状态要用最新值。 */
    private OfficialProjectionTask claimable(OfficialProjectionTask task, String claimId, long now) {
        // toBuilder 保留发送资格相关字段：投影认领不该顺带清掉别人的发送租约
        OfficialProjectionTask.SyncTask next = task.task().toBuilder()
                .state(OfficialProjectionStates.CLAIMED)
                .leaseOwner(claimId)
                .leaseUntil(now + properties.leaseMs())
                .claimId(claimId)
                .retryable(true)
                .build();
        return task.withTask(next);
    }

    /**
     * 分批写 ES，批内逐项判定，失败项按文档粒度重试（{@code bulkRetryRounds} 轮）。
     * 任何一轮整体 IO 失败都不再继续重试，直接进入"安排退避"，避免把一次 ES 抖动放大成 N 次尖叫。
     */
    private void projectDocs(LinkedHashMap<Long, Prepared> pending, String claimId, long now,
                             List<OfficialProjectionReport.Item> items) {
        int rounds = Math.max(1, properties.getBulkRetryRounds());
        String lastError = null;
        for (int round = 0; round < rounds && !pending.isEmpty(); round++) {
            List<OfficialEsDoc> docs = pending.values().stream().map(Prepared::doc).toList();
            OfficialEsSink.BulkResult result;
            try {
                for (String index : new LinkedHashSet<>(docs.stream().map(OfficialEsDoc::index).toList())) {
                    sink.ensureIndex(index);
                }
                result = sink.bulk(docs);
            } catch (IOException | RuntimeException e) {
                lastError = e.getMessage();
                log.warn("official bulk 失败 round={} docs={}: {}", round + 1, docs.size(), e.getMessage());
                break;
            }
            Map<Long, OfficialEsSink.Item> byId = new LinkedHashMap<>();
            for (OfficialEsSink.Item item : result.items()) {
                byId.put(item.docId(), item);
            }
            List<Map.Entry<Long, Prepared>> snapshot = new ArrayList<>(pending.entrySet());
            for (Map.Entry<Long, Prepared> entry : snapshot) {
                Prepared prepared = entry.getValue();
                OfficialEsSink.Item item = byId.get(entry.getKey());
                if (item == null) {
                    lastError = "bulk 响应缺 " + entry.getKey() + " 的结果";
                    continue;   // 留在 pending 里下轮重试
                }
                if (item.status() >= 200 && item.status() < 300) {
                    items.add(recordProjected(prepared, claimId, false, prepared.doc().version(), now));
                    pending.remove(entry.getKey());
                } else if (item.status() == 409) {
                    handleConflict(prepared, claimId, now, items);
                    pending.remove(entry.getKey());
                } else if (isPermanent(item)) {
                    items.add(recordFailure(prepared.task(), claimId,
                            "不可重试: " + item.status() + " " + item.errorType() + " " + item.errorMessage(),
                            true, now));
                    pending.remove(entry.getKey());
                } else {
                    lastError = item.status() + " " + item.errorType() + " " + item.errorMessage();
                    // 留在 pending：只重试失败项
                }
            }
        }
        for (Prepared prepared : pending.values()) {
            items.add(recordFailure(prepared.task(), claimId,
                    "ES 写入失败: " + (lastError == null ? "未知" : lastError), false, now));
        }
    }

    /** 400 且是 mapping/解析错误 = 重投一万次也一样，必须判永久失败（规格 §8 第 5 行）。 */
    private boolean isPermanent(OfficialEsSink.Item item) {
        if (item.status() != 400) {
            return false;
        }
        String type = item.errorType() == null ? "" : item.errorType();
        return type.contains("strict_dynamic_mapping_exception")
                || type.contains("mapper_parsing_exception")
                || type.contains("illegal_argument_exception");
    }

    /**
     * 409 判定：strict external 下"同版本也会冲突"（重复投递的常态），
     * 所以必须取已有文档核实 <b>版本 + 摘要</b>：都对上才算成功，否则隔离。
     */
    private void handleConflict(Prepared prepared, String claimId, long now,
                                List<OfficialProjectionReport.Item> items) {
        OfficialEsDoc doc = prepared.doc();
        Optional<OfficialEsSink.Existing> existing;
        try {
            existing = sink.existing(doc.docId(), prepared.task().datasetKey());
        } catch (IOException | RuntimeException e) {
            items.add(recordFailure(prepared.task(), claimId, "409 核实失败: " + e.getMessage(), false, now));
            return;
        }
        if (existing.isEmpty()) {
            // 真实环境踩到过：文档被删掉后墓碑版本比原 external 版本还高，
            // 再用同一版本严格写入永远 409，而核实又读不到文档（删了）。
            // 这不是"刷新延迟"，bump 一版立刻写一次才收敛；同版异内容仍然走隔离分支。
            OfficialEsDoc bumped = new OfficialEsDoc(doc.docId(), doc.index(), doc.version() + 1,
                    doc.digest(), doc.source());
            try {
                OfficialEsSink.BulkResult retry = sink.bulk(List.of(bumped));
                OfficialEsSink.Item rewritten = retry.items().isEmpty() ? null : retry.items().get(0);
                if (rewritten != null && rewritten.status() >= 200 && rewritten.status() < 300) {
                    items.add(recordProjected(prepared, claimId, false, bumped.version(), now));
                    return;
                }
                items.add(recordFailure(prepared.task(), claimId,
                        "409 且文档不存在，bump 重写失败: "
                                + (rewritten == null ? "无结果" : rewritten.status() + " " + rewritten.errorMessage()),
                        false, now));
            } catch (IOException | RuntimeException e) {
                items.add(recordFailure(prepared.task(), claimId, "409 且文档不存在，bump 重写异常: " + e.getMessage(),
                        false, now));
            }
            return;
        }
        OfficialEsSink.Existing got = existing.get();
        boolean sameVersion = got.version() == doc.version();
        boolean sameDigest = got.digest() != null && got.digest().equals(doc.digest());
        if (sameVersion && sameDigest) {
            items.add(recordProjected(prepared, claimId, true, got.version(), now));
            return;
        }
        String reason = "409 核实不符: es v" + got.version() + " digest=" + shortDigest(got.digest())
                + " 期望 v" + doc.version() + " digest=" + shortDigest(doc.digest());
        items.add(quarantine(prepared.task(), claimId, reason, now));
    }

    private OfficialProjectionReport.Item recordProjected(Prepared prepared, String claimId, boolean stale,
                                                          long esVersion, long now) {
        try {
            boolean ok = store.markProjected(prepared.task().officialKey(), prepared.task().taskId(), claimId,
                    prepared.task().version(), prepared.doc().docId(), esVersion, stale, now);
            if (!ok) {
                // 租约被接管或版本已推进：别人会负责，重复投递无害
                return item(prepared.task(), OfficialProjectionReport.Outcome.LOST_LEASE,
                        "写成功但状态未落（租约被接管）");
            }
            return item(prepared.task(), stale ? OfficialProjectionReport.Outcome.STALE_ACCEPTED
                    : OfficialProjectionReport.Outcome.PROJECTED, "esVersion=" + esVersion);
        } catch (RuntimeException e) {
            return item(prepared.task(), OfficialProjectionReport.Outcome.STATE_UNRECORDED,
                    "写 ES 成功但回写 Mongo 失败: " + e.getMessage());
        }
    }

    private OfficialProjectionReport.Item quarantine(OfficialProjectionTask task, String claimId,
                                                     String reason, long now) {
        try {
            boolean ok = store.quarantine(task.officialKey(), task.taskId(), claimId, task.version(),
                    trim(reason), now);
            return item(task, ok ? OfficialProjectionReport.Outcome.QUARANTINED
                    : OfficialProjectionReport.Outcome.LOST_LEASE, trim(reason));
        } catch (RuntimeException e) {
            return item(task, OfficialProjectionReport.Outcome.STATE_UNRECORDED,
                    "隔离状态写入失败: " + e.getMessage());
        }
    }

    /**
     * 失败处理：先算新 attempts 与退避，再一次性条件更新。
     * 写入失败（异常或条件不满足）都不能声称"义务已保留"。
     */
    private OfficialProjectionReport.Item recordFailure(OfficialProjectionTask task, String claimId,
                                                        String error, boolean permanent, long now) {
        int attempts = task.task() == null ? 1 : task.task().attempts() + 1;
        boolean exhausted = permanent || attempts >= properties.getMaxAttempts();
        long nextAttemptAt = exhausted ? 0L
                : now + Math.max(1L, properties.getRetryBackoffSeconds()) * attempts * 1000L;
        try {
            boolean ok = store.markFailedAttempt(task.officialKey(), task.taskId(), claimId, task.version(),
                    attempts, trim(error), permanent, nextAttemptAt, now);
            if (!ok) {
                return item(task, OfficialProjectionReport.Outcome.LOST_LEASE,
                        "失败但状态未落（租约被接管）");
            }
            return item(task, exhausted ? OfficialProjectionReport.Outcome.FAILED_RETAINED
                            : OfficialProjectionReport.Outcome.RETRY_SCHEDULED,
                    "attempts=" + attempts + (exhausted ? "（已落 FAILED，保留补偿义务）" : "") + " " + trim(error));
        } catch (RuntimeException e) {
            return item(task, OfficialProjectionReport.Outcome.STATE_UNRECORDED,
                    "失败且状态写入异常: " + e.getMessage());
        }
    }

    private static OfficialProjectionReport.Item item(OfficialProjectionTask task,
                                                      OfficialProjectionReport.Outcome outcome, String detail) {
        return new OfficialProjectionReport.Item(task.officialKey(), task.taskId(), task.version(), outcome,
                detail);
    }

    private static String trim(String error) {
        if (error == null) {
            return null;
        }
        String v = error.trim();
        return v.length() <= 500 ? v : v.substring(0, 500);
    }

    private static String shortDigest(String digest) {
        if (digest == null) {
            return "null";
        }
        return digest.length() <= 8 ? digest : digest.substring(0, 8);
    }

    private record Carried(OfficialProjectionTask task, long commentId) {
    }

    private record Prepared(OfficialProjectionTask task, OfficialEsDoc doc) {
    }
}
