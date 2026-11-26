package com.xiaomi.eagle.platform.cleaned;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.platform.PlatformProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 清洗库只读统计实现：按需 JDBC 读 {@code product_psi_acc}，不进 Spring 主数据源。
 *
 * <p>三条硬口径：
 * <ol>
 *   <li>只取 {@code channel = 'ALL'}。库里 ALL 与 OWN 是同一套数字，加在一起会翻倍；</li>
 *   <li>PSI = (好评 - 差评) / (好评 + 差评) × 100，分母不含中评，统一走 {@link Metrics}；</li>
 *   <li>对外 SKU 名用 {@code product.name}，过滤用 {@code product.id}，与 H2 演示返回同一套中文名。</li>
 * </ol>
 * 读失败直接抛业务异常，不静默退回 H2，也不拿模拟数顶上。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MysqlCleanedStatsPort implements CleanedStatsPort {

    /** 清洗库只有这一套数字是有效的看板口径 */
    private static final String CHANNEL_ALL = "ALL";

    private final PlatformProperties properties;

    @Override
    public ViewModels.Overview overview(LocalDate start, LocalDate end, String skuName, String categoryName) {
        List<Row> rows = loadRows(start, end, skuName, categoryName);
        Sums sums = Sums.of(rows);

        // 环比：与前一等长窗口对比；没有起止日就不算环比，避免拿全量当窗口
        Double prevPsi = null;
        Double psiChange = null;
        Double volumeChange = null;
        if (start != null && end != null && !end.isBefore(start)) {
            long days = ChronoUnit.DAYS.between(start, end) + 1;
            LocalDate prevStart = start.minusDays(days);
            LocalDate prevEnd = start.minusDays(1);
            Sums prev = Sums.of(loadRows(prevStart, prevEnd, skuName, categoryName));
            prevPsi = Metrics.psi(prev.good, prev.bad);
            if (sums.psi() != null && prevPsi != null) {
                psiChange = Metrics.scale2(sums.psi() - prevPsi);
            }
            if (prev.total() > 0) {
                volumeChange = Metrics.rate(sums.total() - prev.total(), prev.total());
            }
        }

        return ViewModels.Overview.builder()
                .totalComments(sums.total())
                .goodCount(sums.good)
                .midCount(sums.mid)
                .badCount(sums.bad)
                .psi(sums.psi())
                .goodRate(sums.goodRate())
                .badRate(sums.badRate())
                // 清洗库无追评字段，这里固定 0，不拿别的口径凑数
                .appendCount(0L)
                .industryAvgPsi(industryAvg(rows))
                .prevPsi(prevPsi)
                .psiChange(psiChange)
                .volumeChange(volumeChange)
                .build();
    }

    @Override
    public List<ViewModels.TrendPoint> trend(LocalDate start, LocalDate end,
                                             String skuName, String categoryName,
                                             String period, Integer periods) {
        List<Row> rows = loadRows(start, end, skuName, categoryName);
        String unit = period == null || period.isBlank() ? "day" : period.trim().toLowerCase(Locale.ROOT);

        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (Row row : rows) {
            String key = periodKey(row.date(), unit);
            long[] b = buckets.computeIfAbsent(key, k -> new long[3]);
            b[0] += row.good();
            b[1] += row.mid();
            b[2] += row.bad();
        }

        List<String> keys = fillKeys(start, end, unit, buckets, periods);
        List<ViewModels.TrendPoint> points = new ArrayList<>();
        for (String key : keys) {
            long[] b = buckets.getOrDefault(key, new long[3]);
            long total = b[0] + b[1] + b[2];
            points.add(ViewModels.TrendPoint.builder()
                    .period(key)
                    .goodCount(b[0])
                    .midCount(b[1])
                    .badCount(b[2])
                    .total(total)
                    .psi(Metrics.psi(b[0], b[2]))
                    .goodRate(Metrics.rate(b[0], total))
                    .badRate(Metrics.rate(b[2], total))
                    .build());
        }
        return points;
    }

    @Override
    public List<ViewModels.RankItem> skuRanking(LocalDate start, LocalDate end, String categoryName, int limit) {
        List<Row> rows = loadRows(start, end, null, categoryName);
        Map<String, long[]> grouped = new LinkedHashMap<>();
        for (Row row : rows) {
            long[] b = grouped.computeIfAbsent(row.skuName(), k -> new long[3]);
            b[0] += row.good();
            b[1] += row.mid();
            b[2] += row.bad();
        }
        return toRank(grouped, limit);
    }

    @Override
    public List<ViewModels.RankItem> categoryRanking(LocalDate start, LocalDate end, String skuName, int limit) {
        List<Row> rows = loadRows(start, end, skuName, null);
        Map<String, long[]> grouped = new LinkedHashMap<>();
        for (Row row : rows) {
            long[] b = grouped.computeIfAbsent(row.categoryName(), k -> new long[3]);
            b[0] += row.good();
            b[1] += row.mid();
            b[2] += row.bad();
        }
        return toRank(grouped, limit);
    }

    // ------------------------------------------------------------------ 取数

    private List<Row> loadRows(LocalDate start, LocalDate end, String skuName, String categoryName) {
        String skuId = resolveSkuId(skuName);
        List<String> categoryIds = resolveCategoryIds(categoryName);

        StringBuilder sql = new StringBuilder("""
                SELECT psa.stat_date, psa.sku_id, p.name AS sku_name, p.category_id,
                       c.name AS category_name,
                       psa.positive_count, psa.neutral_count, psa.negative_count
                  FROM product_psi_acc psa
                  JOIN product p ON p.id = psa.sku_id
                  LEFT JOIN category c ON c.id = p.category_id
                 WHERE psa.channel = ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(CHANNEL_ALL);
        if (start != null) {
            sql.append(" AND psa.stat_date >= ?");
            args.add(Date.valueOf(start));
        }
        if (end != null) {
            sql.append(" AND psa.stat_date <= ?");
            args.add(Date.valueOf(end));
        }
        if (skuId != null) {
            sql.append(" AND psa.sku_id = ?");
            args.add(skuId);
        }
        if (!categoryIds.isEmpty()) {
            sql.append(" AND p.category_id IN (").append("?,".repeat(categoryIds.size() - 1)).append("?)");
            args.addAll(categoryIds);
        }
        sql.append(" ORDER BY psa.stat_date, psa.sku_id");

        List<Row> rows = new ArrayList<>();
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            conn.setReadOnly(true);
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Row(
                            rs.getDate("stat_date").toLocalDate(),
                            rs.getString("sku_id"),
                            rs.getString("sku_name"),
                            rs.getString("category_name") == null ? "未知品类" : rs.getString("category_name"),
                            rs.getLong("positive_count"),
                            rs.getLong("neutral_count"),
                            rs.getLong("negative_count")));
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("cleaned-stats load failed type={}", e.getClass().getSimpleName());
            throw new BusinessException("清洗库统计读取失败：" + e.getClass().getSimpleName()
                    + "；请确认 eagle_beauty_demo 已导入且 EAGLE_PLATFORM_DB_PASSWORD 已注入");
        }
        return rows;
    }

    /** 中文名或标准 ID 都能匹配；都匹配不到时明确报错，避免空结果被当成「没数据」。 */
    private String resolveSkuId(String skuName) {
        if (!StringUtils.hasText(skuName)) {
            return null;
        }
        String text = skuName.trim();
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM product WHERE id = ? OR name = ? LIMIT 1")) {
            conn.setReadOnly(true);
            ps.setString(1, text);
            ps.setString(2, text);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        } catch (Exception e) {
            throw new BusinessException("清洗库统计读取失败：" + e.getClass().getSimpleName());
        }
        throw new BusinessException("清洗库中没有商品：" + text);
    }

    /** 品类支持名称或 ID；一级品类会带上所有子孙品类，和现有下钻行为一致。 */
    private List<String> resolveCategoryIds(String categoryName) {
        if (!StringUtils.hasText(categoryName)) {
            return List.of();
        }
        String text = categoryName.trim();
        Map<String, String> parents = new LinkedHashMap<>();
        String rootId = null;
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement("SELECT id, parent_id FROM category")) {
            conn.setReadOnly(true);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    parents.put(id, rs.getString(2));
                }
            }
            try (PreparedStatement match = conn.prepareStatement(
                    "SELECT id FROM category WHERE id = ? OR name = ? LIMIT 1")) {
                match.setString(1, text);
                match.setString(2, text);
                try (ResultSet rs = match.executeQuery()) {
                    if (rs.next()) {
                        rootId = rs.getString(1);
                    }
                }
            }
        } catch (Exception e) {
            throw new BusinessException("清洗库统计读取失败：" + e.getClass().getSimpleName());
        }
        if (rootId == null) {
            throw new BusinessException("清洗库中没有品类：" + text);
        }
        List<String> ids = new ArrayList<>();
        ids.add(rootId);
        for (String candidate : parents.keySet()) {
            String cur = candidate;
            int guard = 0;
            while (cur != null && guard++ < 10) {
                if (rootId.equals(cur)) {
                    if (!ids.contains(candidate)) {
                        ids.add(candidate);
                    }
                    break;
                }
                cur = parents.get(cur);
            }
        }
        return ids;
    }

    private Connection open() throws Exception {
        PlatformProperties.CleanedDb db = properties.getCleanedDb();
        if (db == null || !db.isEnabled()) {
            throw new BusinessException("清洗库统计未启用：eagle.platform.cleaned-db.enabled=false");
        }
        if (!StringUtils.hasText(db.getUrl())) {
            throw new BusinessException("清洗库统计未配置 eagle.platform.cleaned-db.url");
        }
        if (!StringUtils.hasText(db.getPassword())) {
            throw new BusinessException("清洗库统计缺少 EAGLE_PLATFORM_DB_PASSWORD，已拒绝连接（不退回 H2 数字）");
        }
        Class.forName("com.mysql.cj.jdbc.Driver");
        DriverManager.setLoginTimeout(3);
        return DriverManager.getConnection(db.getUrl(), db.getUsername(), db.getPassword());
    }

    // ------------------------------------------------------------------ 计算

    private Double industryAvg(List<Row> rows) {
        Map<String, long[]> bySku = new LinkedHashMap<>();
        for (Row row : rows) {
            long[] b = bySku.computeIfAbsent(row.skuId(), k -> new long[3]);
            b[0] += row.good();
            b[1] += row.mid();
            b[2] += row.bad();
        }
        List<Double> psis = bySku.values().stream()
                .map(b -> Metrics.psi(b[0], b[2]))
                .filter(Objects::nonNull)
                .toList();
        if (psis.isEmpty()) {
            return null;
        }
        return Metrics.scale2(psis.stream().mapToDouble(Double::doubleValue).average().orElse(0));
    }

    private List<ViewModels.RankItem> toRank(Map<String, long[]> grouped, int limit) {
        List<ViewModels.RankItem> items = new ArrayList<>();
        grouped.forEach((name, b) -> {
            long total = b[0] + b[1] + b[2];
            items.add(ViewModels.RankItem.builder()
                    .name(name)
                    .code(name)
                    .total(total)
                    .goodCount(b[0])
                    .midCount(b[1])
                    .badCount(b[2])
                    .psi(Metrics.psi(b[0], b[2]))
                    .goodRate(Metrics.rate(b[0], total))
                    .badRate(Metrics.rate(b[2], total))
                    .build());
        });
        items.sort(Comparator.comparing(ViewModels.RankItem::getPsi,
                Comparator.nullsLast(Comparator.reverseOrder())));
        for (int i = 0; i < items.size(); i++) {
            items.get(i).setRank(i + 1);
        }
        return items.size() > limit ? new ArrayList<>(items.subList(0, limit)) : items;
    }

    /** 与 StatisticsService 完全一致的桶键：日 yyyy-MM-dd、周 yyyy-Www、月 yyyy-MM。 */
    private String periodKey(LocalDate date, String period) {
        if ("week".equals(period)) {
            WeekFields wf = WeekFields.ISO;
            return date.get(WeekFields.ISO.weekBasedYear()) + "-W"
                    + String.format(Locale.ROOT, "%02d", date.get(wf.weekOfWeekBasedYear()));
        }
        if ("month".equals(period)) {
            return YearMonth.from(date).toString();
        }
        return date.toString();
    }

    /** 有起止日就补齐空桶（与 H2 行为一致）；没有就按已有数据取最近 periods 个桶。 */
    private List<String> fillKeys(LocalDate start, LocalDate end, String period,
                                  Map<String, long[]> buckets, Integer periods) {
        if (start != null && end != null) {
            List<String> keys = new ArrayList<>();
            if ("month".equals(period)) {
                for (YearMonth m = YearMonth.from(start); !m.isAfter(YearMonth.from(end)); m = m.plusMonths(1)) {
                    keys.add(m.toString());
                }
            } else if ("week".equals(period)) {
                LinkedHashSet<String> set = new LinkedHashSet<>();
                for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                    set.add(periodKey(d, period));
                }
                keys.addAll(set);
            } else {
                for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                    keys.add(d.toString());
                }
            }
            return keys;
        }
        int limit = periods == null ? 30 : periods;
        List<String> keys = new ArrayList<>(buckets.keySet());
        keys.sort(Comparator.naturalOrder());
        return keys.size() > limit ? keys.subList(keys.size() - limit, keys.size()) : keys;
    }

    /** 一行日快照；channel 已在 SQL 固定为 ALL。 */
    private record Row(LocalDate date, String skuId, String skuName, String categoryName,
                       long good, long mid, long bad) {
    }

    /** 三个情感计数的一次汇总。 */
    private record Sums(long good, long mid, long bad) {

        static Sums of(List<Row> rows) {
            long good = 0;
            long mid = 0;
            long bad = 0;
            for (Row row : rows) {
                good += row.good();
                mid += row.mid();
                bad += row.bad();
            }
            return new Sums(good, mid, bad);
        }

        long total() {
            return good + mid + bad;
        }

        Double psi() {
            return Metrics.psi(good, bad);
        }

        Double goodRate() {
            return Metrics.rate(good, total());
        }

        Double badRate() {
            return Metrics.rate(bad, total());
        }
    }
}
