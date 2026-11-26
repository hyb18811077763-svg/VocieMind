package com.xiaomi.eagle.official.readiness;

import com.xiaomi.eagle.collect.caifeng.CollectCoverage;
import com.xiaomi.eagle.collect.caifeng.CollectCoverageRepository;
import com.xiaomi.eagle.query.ProductCatalogPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 从采集台账（{@code collect_coverage}）读「预期台账」。
 *
 * <p>核心规则：<b>没有台账 ≠ 确实没数据</b>。三类「没有」必须分开：
 * <ol>
 *   <li>SKU/平台从未纳入跟踪（NOT_TRACKED）：台账里本来就没有它的预期记录，
 *       判 {@code LEDGER_MISSING}，不许用搜索可见 0 条冒充真零；</li>
 *   <li>跟踪过、但本窗口没有任何台账（例如只有前一天的记录）：缺本窗口证据，
 *       同样 {@code LEDGER_MISSING}——窗口外的日期不能借；</li>
 *   <li>窗口内有台账，但某些平台/某些天没完整覆盖（GAP / PLANNED / 缺行）：
 *       {@code COLLECT_GAP}，点名缺失的平台与日期。</li>
 * </ol>
 *
 * <p>平台维度：平台=null 时，按「该 SKU 在本窗口出现的平台集合」逐个核对，
 * 每个平台的每个采集类型（PRODUCT / COMMENT）都必须当天完整覆盖；<b>任一平台缺都不算完整</b>，
 * 完成态只按 {@code COMPLETE} / {@code COMPLETE_EMPTY} 认，GAP 与 PLANNED 都不算。
 * 不允许某个平台的完成记录掩盖同日另一个平台的缺口。
 */
@Slf4j
@Component
public class JpaOfficialScopeCoveragePort implements OfficialScopeCoveragePort {

    private final CollectCoverageRepository coverage;
    private final ProductCatalogPort catalog;

    public JpaOfficialScopeCoveragePort(CollectCoverageRepository coverage, ProductCatalogPort catalog) {
        this.coverage = coverage;
        this.catalog = catalog;
    }

    @Override
    public Ledger ledger(OfficialReadinessScope scope) {
        if (scope == null || scope.from() == null || scope.to() == null) {
            // 没有窗口就没有「这几天采过没有」这个问题：调用方（全盘巡检）走投影+可见性即可。
            return Ledger.missing("no-window");
        }
        LocalDate from = scope.from();
        LocalDate to = scope.to();
        if (scope.hasSku()) {
            return skuLedger(scope, from, to);
        }
        return wholeDatasetLedger(scope, from, to);
    }

    private Ledger skuLedger(OfficialReadinessScope scope, LocalDate from, LocalDate to) {
        List<Long> productIds = productIdsOf(scope.sku());
        if (productIds.isEmpty()) {
            log.info("official 就绪台账：SKU {} 在商品维表里查不到，按未纳入跟踪（NOT_TRACKED）处理", scope.sku());
            return Ledger.notTracked("sku=" + scope.sku() + "|not-in-catalog");
        }
        List<CollectCoverage> rows = new ArrayList<>();
        Set<String> everPlatforms = new LinkedHashSet<>();
        boolean tracked = false;
        for (Long productId : productIds) {
            List<String> platforms = coverage.findDistinctPlatformsByProductId(productId);
            if (platforms != null) {
                everPlatforms.addAll(platforms);
            }
            if (platforms != null && !platforms.isEmpty()) {
                tracked = true;
            }
            rows.addAll(coverage.findByProductIdAndBizDateBetweenOrderByBizDateAsc(productId, from, to));
        }
        String ref = "sku=" + scope.sku() + "|days=" + from + ".." + to + "|rows=" + rows.size()
                + "|everPlatforms=" + new TreeSet<>(everPlatforms);
        if (rows.isEmpty()) {
            return tracked ? Ledger.missing(ref) : Ledger.notTracked(ref);
        }
        return evaluate(scope, rows, everPlatforms, from, to, ref);
    }

    private Ledger wholeDatasetLedger(OfficialReadinessScope scope, LocalDate from, LocalDate to) {
        List<CollectCoverage> rows = coverage.findByBizDateBetweenOrderByBizDateAsc(from, to);
        String ref = "whole|days=" + from + ".." + to + "|rows=" + rows.size();
        if (rows.isEmpty()) {
            // 全盘没有窗口内台账：只能看历史上到底有没有采集过，避免把「未接入」说成「缺数据」
            boolean tracked = coverage.count() > 0;
            return tracked ? Ledger.missing(ref) : Ledger.notTracked(ref);
        }
        return evaluate(scope, rows, Set.of(), from, to, ref);
    }

    private Ledger evaluate(OfficialReadinessScope scope, List<CollectCoverage> rows, Set<String> everPlatforms,
                            LocalDate from, LocalDate to, String ref) {
        String filter = normalize(scope.platform());
        // 平台 -> 日期 -> 采集类型 -> 当天记录（同一平台/天/类型应只有一行，唯一键保证）
        Map<String, Map<LocalDate, Map<String, CollectCoverage>>> byPlatform = new LinkedHashMap<>();
        Set<String> platforms = new LinkedHashSet<>();
        for (CollectCoverage row : rows) {
            String platform = normalize(row.getPlatform());
            if (filter != null && !filter.equals(platform)) {
                continue;
            }
            platforms.add(platform);
            String task = row.getTaskType() == null ? "*" : row.getTaskType().trim().toUpperCase(Locale.ROOT);
            byPlatform.computeIfAbsent(platform, key -> new LinkedHashMap<>())
                    .computeIfAbsent(row.getBizDate(), key -> new LinkedHashMap<>())
                    .put(task, row);
        }

        if (filter != null && platforms.isEmpty()) {
            // 显式平台：历史跟踪过（只是本窗口没记录）→ 缺预期台账；从未跟踪 → NOT_TRACKED
            boolean platformEver = everPlatforms.stream().map(JpaOfficialScopeCoveragePort::normalize)
                    .anyMatch(filter::equals);
            if (!platformEver && everPlatforms.isEmpty() && !rows.isEmpty()) {
                // 全盘：窗口里有其它平台的台账，说明采集在用，只是这个平台本窗口没记录
                platformEver = true;
            }
            return platformEver ? Ledger.missing(ref) : Ledger.notTracked(ref + "|platform=" + filter);
        }
        if (platforms.isEmpty()) {
            boolean tracked = !everPlatforms.isEmpty();
            return tracked ? Ledger.missing(ref) : Ledger.notTracked(ref);
        }

        Set<LocalDate> uncovered = new TreeSet<>();
        Set<LocalDate> pending = new TreeSet<>();
        List<Ledger.PlatformGap> gaps = new ArrayList<>();
        for (String platform : platforms) {
            Map<LocalDate, Map<String, CollectCoverage>> byDay = byPlatform.get(platform);
            // 该平台在本窗口出现过的采集类型：每种都必须当天完整覆盖，不能拿 PRODUCT 完成盖住 COMMENT 未采
            Set<String> tasks = new TreeSet<>();
            for (Map<String, CollectCoverage> dayRows : byDay.values()) {
                tasks.addAll(dayRows.keySet());
            }
            List<LocalDate> platformGapDays = new ArrayList<>();
            for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
                Map<String, CollectCoverage> dayRows = byDay.getOrDefault(day, Map.of());
                boolean complete = !tasks.isEmpty();
                boolean dayPending = false;
                for (String task : tasks) {
                    CollectCoverage row = dayRows.get(task);
                    if (row == null || !row.complete()) {
                        complete = false;
                        if (row != null && row.pending()) {
                            dayPending = true;
                        }
                    }
                }
                if (!complete) {
                    uncovered.add(day);
                    platformGapDays.add(day);
                    if (dayPending) {
                        pending.add(day);
                    }
                }
            }
            if (!platformGapDays.isEmpty()) {
                gaps.add(new Ledger.PlatformGap(platform, platformGapDays));
            }
        }
        return Ledger.present(ref + "|platforms=" + new TreeSet<>(platforms)
                        + "|gaps=" + gaps.size(), new ArrayList<>(uncovered), new ArrayList<>(pending),
                platforms, gaps);
    }

    private List<Long> productIdsOf(String sku) {
        List<Long> ids = new ArrayList<>();
        String wanted = sku.trim();
        for (ProductCatalogPort.Row row : catalog.products()) {
            if (row.sku() != null && row.sku().trim().equalsIgnoreCase(wanted) && row.id() != null) {
                ids.add(row.id());
            }
        }
        return ids;
    }

    private static String normalize(String platform) {
        return platform == null ? null : platform.trim().toUpperCase(Locale.ROOT);
    }
}
