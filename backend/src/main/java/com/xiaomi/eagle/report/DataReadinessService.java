package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.Utf8Text;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据就绪检查：把「目标日期有没有数据」判定成凭据，而不是看「全局最大日期」。
 *
 * <p>旧实现的坑：任意一条评论的日期都当水位、任意一个完成批次都算就绪，于是
 * 「昨天的批次完成」会让今天的日报直接开跑，出报告时今天其实是空的；两个数据集之间也会互相放行。
 *
 * <p>现在的判定顺序：
 * <ol>
 *   <li>报告窗口由任务范围决定：日报 {@code [bizDate 00:00, bizDate+1 00:00)}；
 *       周报按周一到周日与数据集区间取交集，**逐日**核对；</li>
 *   <li>演示数据集：数据集覆盖该日且 {@code completed=true}，水位（最后一条评论日期）也要到该日；</li>
 *   <li>导入数据集：必须存在「数据集匹配 + 状态完成 + 覆盖范围包含该日」的批次；</li>
 *   <li>ES 已接管日报取数时，逐日核对「数据集 + 业务日」的完成凭据；商品日报再按同范围核对商品条数；</li>
 *   <li>覆盖完整且条数为 0 才算「确认零评论」，缺覆盖一律 {@code WAITING_DATA}。</li>
 * </ol>
 *
 * <p>生产接入：把 {@link #dayCovered} 换成 Spark 批次 / NLP 复核 / ES 水位三段探测，
 * 上层只依赖 {@link ReportModels.Readiness}，不必改任务编排。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "eagle.report.readiness-mode", havingValue = "demo", matchIfMissing = true)
public class DataReadinessService implements ReportReadinessPort {

    private static final List<String> FINISHED_BATCH = List.of("SUCCESS", "PARTIAL");

    public static final String BLOCK_SPARK = "SPARK_WATERMARK";
    public static final String BLOCK_NLP = "NLP_REVIEW";
    public static final String BLOCK_ES = "ES_WATERMARK";
    public static final String BLOCK_IMPORT = "IMPORT_BATCH";

    private final BeautyDemoDatasetService datasetService;
    private final CommentRepository commentRepository;
    private final ReviewImportBatchRepository batchRepository;
    private final ReportProperties properties;
    private final com.xiaomi.eagle.search.es.EsProperties esProperties;
    private final org.springframework.beans.factory.ObjectProvider<com.xiaomi.eagle.search.es.EsReviewSearchPort> esPortProvider;
    private final org.springframework.beans.factory.ObjectProvider<com.xiaomi.eagle.search.sync.ReviewSyncService> syncProvider;

    @Override
    @Transactional(readOnly = true)
    public ReportModels.Readiness check(ReportModels.ReportScope scope) {
        ViewModels.DatasetView dataset = datasetService.currentForDataset(scope.datasetKey());
        if (dataset == null) dataset = datasetService.current();
        LocalDate bizDate = scope.bizDate();
        List<LocalDate> days = daysOf(scope, dataset);
        LocalDate windowStart = days.get(0);
        LocalDate windowEnd = days.get(days.size() - 1).plusDays(1);
        List<LocalDate> compareDays = compareDays(scope, dataset, days);

        LocalDateTime watermark = commentRepository
                .findFirstByPublishTimeNotNullOrderByPublishTimeDesc()
                .map(com.xiaomi.eagle.entity.Comment::getPublishTime).orElse(null);
        LocalDate watermarkDate = watermark == null ? null : watermark.toLocalDate();

        // ① 优先完整数据集键，旧别名仅作兼容；不能把 ds:电商:demo 截成 beauty-demo 后漏掉完成批次。
        List<ReviewImportBatch> batches = batchRepository.findByDatasetKeyAndStatusIn(scope.datasetKey(), FINISHED_BATCH);
        if (batches.isEmpty()) batches = batchRepository.findByDatasetKeyAndStatusIn(datasetKeyOf(scope), FINISHED_BATCH);
        // ② 已有本数据集批次时按批次覆盖范围判定，不再受旧内置演示日期限制。
        boolean simulated = batches.isEmpty() && Boolean.TRUE.equals(dataset.getSimulated())
                && scope.datasetKey().endsWith(":demo");

        // 逐日核对：周报缺一天就等，绝不拿 6 天的数据冒充一周
        Map<String, String> covered = new LinkedHashMap<>();
        List<LocalDate> uncovered = new ArrayList<>();
        for (LocalDate day : days) {
            boolean ok = coverage(covered, day, simulated, dataset, batches, watermarkDate);
            if (!ok) {
                uncovered.add(day);
            }
        }
        boolean compareCovered = true;
        for (LocalDate day : compareDays) {
            compareCovered &= coverage(covered, day, simulated, dataset, batches, watermarkDate);
        }
        // 兼容旧凭据键：current = 报告窗口整体，previous = 对比期首日
        covered.put("current", uncovered.isEmpty() ? "COVERED" : "MISSING");
        if (!compareDays.isEmpty()) {
            covered.put("previous", compareCovered ? "COVERED" : "MISSING");
        }

        String dataVersion = versionOf(dataset, batches, watermark, scope, windowStart,
                days.get(days.size() - 1));

        // ES 已接管日报取数时，就绪必须以索引可见为准：关系库有数据但索引还没追平，
        // 提前生成只会得到一份「少了几十条」的报告，宁可继续等。
        EsGate gate = esGate(scope, days, compareDays, watermark);
        if (gate.blocked()) {
            Map<String, String> esCovered = new LinkedHashMap<>(covered);
            esCovered.put("es", "MISSING");
            ReportModels.Readiness.Credential credential = new ReportModels.Readiness.Credential(
                    scope.datasetKey(), bizDate, windowStart, windowEnd, null, gate.watermark(), false, 0L,
                    BLOCK_ES, gate.note(), dataset.getStartDate(), dataset.getEndDate(), esCovered);
            log.info("report not ready scope={} blocking={} note={}", scope.scopeKey(), BLOCK_ES, gate.note());
            return ReportModels.Readiness.waiting(credential);
        }

        long total = totalOf(scope, days, gate);
        if (!uncovered.isEmpty()) {
            String reason = reasonOf(uncovered, simulated, dataset, batches, watermarkDate);
            String blocking = simulated ? BLOCK_SPARK : BLOCK_IMPORT;
            ReportModels.Readiness.Credential credential = new ReportModels.Readiness.Credential(
                    scope.datasetKey(), bizDate, windowStart, windowEnd, null, watermark, false, total,
                    blocking, reason, dataset.getStartDate(), dataset.getEndDate(), covered);
            log.info("report not ready scope={} blocking={} note={}", scope.scopeKey(), blocking, reason);
            return ReportModels.Readiness.waiting(credential);
        }

        // 快照里留住「读了哪一份索引、水位到哪、范围是否已核对」，历史日报据此可复查
        String version = gate.active()
                ? dataVersion + "|es:" + gate.indexVersion() + "@" + gate.watermark()
                + (gate.coverage() == null ? "" : "|cov:" + gate.coverage().status() + ":"
                + gate.coverage().expected())
                : dataVersion;
        ReportModels.Readiness.Credential credential = new ReportModels.Readiness.Credential(
                scope.datasetKey(), bizDate, windowStart, windowEnd, version,
                gate.active() ? gate.watermark() : watermark, true, total, null,
                total == 0L ? "已确认 " + windowStart + (days.size() > 1 ? "~" + days.get(days.size() - 1) : "")
                        + " 零评论（" + (gate.active() ? "ES 索引已覆盖" : "数据源已就绪") + "）" : null,
                dataset.getStartDate(), dataset.getEndDate(), covered);
        return ReportModels.Readiness.ready(credential);
    }

    /**
     * 报告实际纳入统计的日期：日报一天；周报固定为周一到周日**七个完整业务日**。
     *
     * <p>不能按数据集区间裁剪：只覆盖周一到周五时裁出来的「一周」其实是 5 天，
     * 和周报口径（完整自然周）对不上，演示里也没法解释。缺哪天就报哪天，等数据补齐再发。
     */
    private List<LocalDate> daysOf(ReportModels.ReportScope scope, ViewModels.DatasetView dataset) {
        LocalDate bizDate = scope.bizDate();
        if (!ReportModels.WEEKLY.equals(scope.reportType())) {
            return List.of(bizDate);
        }
        LocalDate monday = bizDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        List<LocalDate> days = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            days.add(monday.plusDays(i));
        }
        return days;
    }

    /** 对比期同样逐日需要覆盖：对比数字缺一天，环比就是错的。 */
    private List<LocalDate> compareDays(ReportModels.ReportScope scope, ViewModels.DatasetView dataset,
                                        List<LocalDate> days) {
        List<LocalDate> out = new ArrayList<>();
        if (ReportModels.WEEKLY.equals(scope.reportType())) {
            LocalDate start = days.get(0).minusWeeks(1);
            for (int i = 0; i < days.size(); i++) {
                LocalDate day = start.plusDays(i);
                if (dataset.getStartDate() == null || !day.isBefore(dataset.getStartDate())) {
                    out.add(day);
                }
            }
        } else {
            out.add(days.get(0).minusDays(1));
        }
        return out;
    }

    /**
     * ES 门禁：以「数据集 + 业务日」的完成凭据判断能否开始生成。
     *
     * <p>只看水位不够：当天只同步了一部分时，最大 publishTime 往往已经越过目标日期，水位看着是齐的。
     * 凭据同时核对「源数据条数 / 未消费事件 / 索引可见条数」，三者不一致就等，绝不把不完整索引当成零条
     * 或完整数据。周报逐日核对；商品日报再按商品条数核对一次。
     */
    private EsGate esGate(ReportModels.ReportScope scope, List<LocalDate> days, List<LocalDate> compareDays,
                          LocalDateTime relationalWatermark) {
        com.xiaomi.eagle.search.es.EsReviewSearchPort port = esPortProvider.getIfAvailable();
        boolean active = port != null && esProperties.isEnabled() && esProperties.getRead().isReport();
        if (!active) {
            return new EsGate(false, false, 0L, relationalWatermark, null, null, null);
        }
        com.xiaomi.eagle.search.sync.ReviewSyncService sync = syncProvider.getIfAvailable();
        if (sync == null) {
            return new EsGate(true, true, 0L, relationalWatermark, null,
                    "ES 已接管日报取数但同步服务不可用，无法核对索引覆盖", null);
        }
        List<LocalDate> all = new ArrayList<>(days);
        all.addAll(compareDays);
        try {
            com.xiaomi.eagle.search.sync.ReviewSyncService.DayCoverage current = null;
            List<String> missing = new ArrayList<>();
            long indexed = 0L;
            long reportIndexed = 0L;
            String indexVersion = null;
            LocalDateTime esWatermark = null;
            for (LocalDate day : all) {
                com.xiaomi.eagle.search.sync.ReviewSyncService.DayCoverage coverage =
                        sync.coverage(scope.datasetKey(), day);
                if (coverage != null && day.equals(scope.bizDate())) {
                    current = coverage;
                }
                long dayCount = coverage == null ? 0L : coverage.indexed();
                if (coverage != null && !coverage.ready()) {
                    // 已有凭据且未 READY：以凭据为准，任何兜底都不能把它放行
                    missing.add(day + "(" + coverage.status() + " " + coverage.indexed() + "/"
                            + coverage.expected() + ")");
                } else if (coverage == null) {
                    // 老日期没有凭据（凭据只保留近几天）：用「当天源条数 vs 索引可见条数」兜底核对，
                    // 相等说明这一天确实齐了。已有凭据却没 READY 时以凭据为准，不被兜底放行。
                    long relationalDay = relationalCount(scope, day, day.plusDays(1), null);
                    com.xiaomi.eagle.search.es.EsReviewSearchPort.Watermark dayWindow =
                            port.window(scope.datasetKey(), day, day.plusDays(1), null);
                    if (dayWindow == null) {
                        // 没有凭据、查询也没给结果：无从核对，交给外层异常分支/水位判定
                        continue;
                    }
                    if (relationalDay == 0L && dayWindow.count() == 0L) {
                        continue;
                    }
                    if (dayWindow.count() != relationalDay) {
                        missing.add(day + "(NO_CREDENTIAL " + dayWindow.count() + "/" + relationalDay + ")");
                    } else {
                        dayCount = relationalDay;
                    }
                }
                indexed += dayCount;
                if (days.contains(day)) {
                    reportIndexed += dayCount;
                }
                if (coverage != null && coverage.indexVersion() != null) {
                    indexVersion = coverage.indexVersion();
                }
                if (coverage != null && coverage.watermark() != null) {
                    LocalDateTime wm = LocalDateTime.parse(coverage.watermark());
                    if (esWatermark == null || wm.isAfter(esWatermark)) {
                        esWatermark = wm;
                    }
                }
            }
            if (!missing.isEmpty()) {
                String note = "索引未就绪：" + String.join("、", missing) + "；源 "
                        + (current == null ? "-" : current.expected()) + " 条 / 索引 "
                        + (current == null ? "-" : current.indexed()) + " 条"
                        + (current == null || current.message() == null ? "" : "；" + current.message());
                return new EsGate(true, true, indexed, esWatermark, indexVersion, note,
                        current == null ? null : current);
            }

            // 商品日报：全数据集覆盖只能证明上游齐了，商品条数必须按同范围自己数
            if (scope.sku() != null && !scope.sku().isBlank()) {
                LocalDate from = days.get(0);
                LocalDate toInclusive = days.get(days.size() - 1);
                long relational = relationalCount(scope, from, toInclusive.plusDays(1), scope.sku());
                com.xiaomi.eagle.search.es.EsReviewSearchPort.Watermark skuWindow =
                        port.window(scope.datasetKey(), from, toInclusive.plusDays(1), scope.sku());
                if (skuWindow.count() != relational) {
                    String note = "商品「" + scope.sku() + "」索引条数与源数据不一致：源 " + relational
                            + " 条 / 索引 " + skuWindow.count() + " 条（" + from + "~" + toInclusive + "）";
                    return new EsGate(true, true, skuWindow.count(), esWatermark, indexVersion, note, current);
                }
                return new EsGate(true, false, relational, esWatermark, indexVersion, null, current);
            }
            return new EsGate(true, false, reportIndexed, esWatermark, indexVersion, null, current);
        } catch (com.xiaomi.eagle.search.es.EsReviewSearchPort.SearchUnavailableException e) {
            return new EsGate(true, true, 0L, relationalWatermark, null,
                    "ES 不可查询：" + e.getMessage(), null);
        } catch (RuntimeException e) {
            return new EsGate(true, true, 0L, relationalWatermark, null,
                    "索引覆盖核对失败：" + e.getMessage(), null);
        }
    }

    /** 报告口径的条数：商品日报按商品数，全盘按数据集窗口数。 */
    private long totalOf(ReportModels.ReportScope scope, List<LocalDate> days, EsGate gate) {
        LocalDate from = days.get(0);
        LocalDate toExclusive = days.get(days.size() - 1).plusDays(1);
        if (scope.sku() != null && !scope.sku().isBlank()) {
            return gate.active() ? gate.count() : relationalCount(scope, from, toExclusive, scope.sku());
        }
        return gate.active() ? gate.count() : relationalCount(scope, from, toExclusive, null);
    }

    /** 与 ES 侧同口径的关系库计数：当天总数 − 别的数据集批次导入的条数（可选再按商品过滤）。 */
    private long relationalCount(ReportModels.ReportScope scope, LocalDate from, LocalDate toExclusive,
                                 String sku) {
        // 批次里的数据集键有两代：旧的 beauty-demo / user，新的 ds:<核心>:demo|user，两种都算「本数据集」
        String datasetKey = scope.datasetKey();
        String legacyKey = datasetKeyOf(scope);
        LocalDateTime start = from.atStartOfDay();
        LocalDateTime end = toExclusive.atStartOfDay();
        if (sku == null || sku.isBlank()) {
            return commentRepository.countByPublishTimeBetween(start, end)
                    - commentRepository.countForeignDatasetBetween(datasetKey, legacyKey, start, end);
        }
        return commentRepository.countBySkuAndPublishTimeBetween(sku, start, end)
                - commentRepository.countForeignDatasetSkuBetween(datasetKey, legacyKey, sku, start, end);
    }

    private record EsGate(boolean active, boolean blocked, long count, LocalDateTime watermark,
                          String indexVersion, String note,
                          com.xiaomi.eagle.search.sync.ReviewSyncService.DayCoverage coverage) {
    }

    /** 某一天是否被覆盖：写入 {@code covered} 并返回结论。 */
    private boolean coverage(Map<String, String> covered, LocalDate day, boolean simulated,
                             ViewModels.DatasetView dataset, List<ReviewImportBatch> batches,
                             LocalDate watermarkDate) {
        boolean ok = dayCovered(day, simulated, dataset, batches, watermarkDate);
        covered.put("day:" + day, ok ? "COVERED" : "MISSING");
        return ok;
    }

    private boolean dayCovered(LocalDate day, boolean simulated, ViewModels.DatasetView dataset,
                               List<ReviewImportBatch> batches, LocalDate watermarkDate) {
        if (simulated) {
            LocalDate start = dataset.getStartDate();
            LocalDate end = dataset.getEndDate();
            boolean complete = Boolean.TRUE.equals(dataset.getCompleted());
            return complete && start != null && end != null
                    && !day.isBefore(start) && !day.isAfter(end)
                    && watermarkDate != null && !watermarkDate.isBefore(day);
        }
        for (ReviewImportBatch batch : batches) {
            LocalDate from = batch.getCoveredStart();
            LocalDate to = batch.getCoveredEnd();
            if (from == null || to == null) {
                // 老批次没有覆盖范围：只认它完成的那一天，不冒充相邻日期
                LocalDateTime finished = batch.getFinishedAt() != null
                        ? batch.getFinishedAt() : batch.getCreatedAt();
                if (finished != null && finished.toLocalDate().equals(day)) {
                    return true;
                }
                continue;
            }
            if (!day.isBefore(from) && !day.isAfter(to)) {
                return true;
            }
        }
        return false;
    }

    private String reasonOf(List<LocalDate> uncovered, boolean simulated, ViewModels.DatasetView dataset,
                            List<ReviewImportBatch> batches, LocalDate watermarkDate) {
        String days = uncovered.size() == 1 ? uncovered.get(0).toString()
                : uncovered.get(0) + "~" + uncovered.get(uncovered.size() - 1) + "（" + uncovered.size() + " 天）";
        if (simulated) {
            if (dataset.getEndDate() == null) {
                return "数据集 " + datasetKeyOf(dataset) + " 还没有任何评论数据";
            }
            if (uncovered.get(uncovered.size() - 1).isAfter(dataset.getEndDate())) {
                return "上游数据水位只到 " + dataset.getEndDate() + "，" + days + " 尚未到达";
            }
            if (!Boolean.TRUE.equals(dataset.getCompleted())) {
                return "数据集处理未结束（completed=false），" + days + " 的统计还不可信";
            }
            return "水位（" + watermarkDate + "）未覆盖 " + days;
        }
        if (batches.isEmpty()) {
            return "数据集 " + datasetKeyOf(dataset) + " 下没有已完成的导入批次，无法确认 " + days;
        }
        return "数据集 " + datasetKeyOf(dataset) + " 已完成的导入批次都没有覆盖 " + days
                + "（覆盖范围见 review_import_batch.covered_start/covered_end）";
    }

    /** scope.datasetKey 形如 ds:美妆:user；批次里存的是 user / beauty-demo（演示数据集沿用旧名）。 */
    private String datasetKeyOf(ReportModels.ReportScope scope) {
        String key = scope.datasetKey();
        int idx = key.lastIndexOf(':');
        String tail = idx >= 0 ? key.substring(idx + 1) : key;
        return "demo".equals(tail) ? "beauty-demo" : tail;
    }

    private String datasetKeyOf(ViewModels.DatasetView dataset) {
        // 兜底再修一次：即便调用方拿到的 industry 是历史乱码，也不能拼进提示与 scopeKey
        String industry = Utf8Text.repairOr(dataset.getIndustry(), "default");
        return industry + (Boolean.TRUE.equals(dataset.getSimulated()) ? ":demo" : ":user");
    }

    private String versionOf(ViewModels.DatasetView dataset, List<ReviewImportBatch> batches,
                             LocalDateTime watermark, ReportModels.ReportScope scope,
                             LocalDate windowStart, LocalDate windowEndInclusive) {
        // 只把覆盖本报告窗口的批次写进版本，避免无关批次让版本串天天变
        List<String> ids = batches.stream()
                .filter(b -> b.getCoveredStart() != null && b.getCoveredEnd() != null
                        && !windowEndInclusive.isBefore(b.getCoveredStart())
                        && !windowStart.isAfter(b.getCoveredEnd()))
                .map(b -> b.getBatchNo() + "@" + b.getDatasetVersion())
                .toList();
        // ③ 凭据只能随本范围的数据改变；后台官方 NLP 的新增量和日期不能反复使演示日报失效。
        long scopedCount = relationalCount(scope, windowStart, windowEndInclusive.plusDays(1), scope.sku());
        LocalDateTime scopedWatermark = batches.isEmpty() ? watermark : null;
        return dataset.getDatasetVersion() + "|comments=" + scopedCount
                + "|watermark=" + (scopedWatermark == null ? "-" : scopedWatermark.withNano(0))
                + "|window=" + windowStart + "~" + windowEndInclusive.plusDays(1)
                + "|batches=" + (ids.isEmpty() ? "-" : String.join(",", ids))
                + "|scope=" + scope.scopeKey();
    }
}
