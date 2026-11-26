package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.repository.BrandRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 历史对比服务 —— 同一款产品或同一家品牌在「日 / 月 / 年」三个粒度上的口碑差异。
 *
 * <p>用于横向比较历史差异、发现口碑劣化趋势。三个粒度分别取最近一段窗口，
 * 与看板完全一致的指标口径：
 * <pre>
 * PSI      = (好评 - 差评) / (好评 + 差评) × 100%   （分母不含中评）
 * 好评率   = 好评 / (好评 + 中评 + 差评) × 100%
 * 差评率   = 差评 / (好评 + 中评 + 差评) × 100%
 * </pre>
 */
@Service
@RequiredArgsConstructor
public class HistoryService {

    /** 日粒度保留天数。 */
    private static final int DAILY_LIMIT = 30;
    /** 月粒度保留月数。 */
    private static final int MONTHLY_LIMIT = 24;
    /** 年粒度保留年数。 */
    private static final int YEARLY_LIMIT = 5;

    private final EntityManager entityManager;
    private final BrandRepository brandRepository;

    /** 单个周期的聚合结果。 */
    public record Point(String period, long total, long goodCount, long midCount, long badCount,
                        Double psi, Double goodRate, Double badRate, Double psiChange) {
    }

    /** 历史对比结果。 */
    public record Compare(String targetType, String targetName,
                          List<Point> daily, List<Point> monthly, List<Point> yearly) {
    }

    /** 按产品（sku）或品牌（brandId）做日 / 月 / 年三个粒度的历史对比。 */
    @Transactional(readOnly = true)
    public Compare compare(String sku, Long brandId, Long categoryId, Long channelId) {
        boolean bySku = StringUtils.hasText(sku);
        String targetName = bySku ? sku
                : (brandId == null ? "全部" : brandRepository.findById(brandId).map(b -> b.getName()).orElse("全部"));

        Map<String, Object> params = new LinkedHashMap<>();
        List<String> conds = new ArrayList<>();
        if (bySku) {
            params.put("sku", sku.trim());
            conds.add("c.sku = :sku");
        } else if (brandId != null) {
            params.put("brandId", brandId);
            conds.add("c.brandId = :brandId");
        }
        if (categoryId != null) {
            params.put("categoryId", categoryId);
            conds.add("c.categoryId = :categoryId");
        }
        if (channelId != null) {
            params.put("channelId", channelId);
            conds.add("c.channelId = :channelId");
        }
        String where = conds.isEmpty() ? "1=1" : String.join(" and ", conds);

        Map<String, long[]> byDay = series("day", where, params);
        Map<String, long[]> byMonth = series("month", where, params);
        Map<String, long[]> byYear = series("year", where, params);

        return new Compare(bySku ? "SKU" : "BRAND", targetName,
                toPoints(byDay, DAILY_LIMIT),
                toPoints(byMonth, MONTHLY_LIMIT),
                toPoints(byYear, YEARLY_LIMIT));
    }

    /** 按粒度聚合（取最近 limit 个周期）。 */
    private Map<String, long[]> series(String granularity, String where, Map<String, Object> params) {
        Query q = entityManager.createQuery(
                "select c.publishTime, c.sentiment from Comment c where " + where + " order by c.publishTime");
        params.forEach(q::setParameter);

        Map<String, long[]> buckets = new TreeMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            LocalDateTime time = (LocalDateTime) row[0];
            int sentiment = row[1] == null ? 0 : ((Number) row[1]).intValue();
            String key = key(time, granularity);
            long[] b = buckets.computeIfAbsent(key, k -> new long[3]);
            if (sentiment > 0) {
                b[0]++;
            } else if (sentiment < 0) {
                b[2]++;
            } else {
                b[1]++;
            }
        }
        if (buckets.size() > limitOf(granularity)) {
            List<String> keys = new ArrayList<>(buckets.keySet());
            keys = keys.subList(keys.size() - limitOf(granularity), keys.size());
            Map<String, long[]> trimmed = new LinkedHashMap<>();
            for (String k : keys) {
                trimmed.put(k, buckets.get(k));
            }
            return trimmed;
        }
        return buckets;
    }

    private int limitOf(String granularity) {
        if ("month".equals(granularity)) {
            return MONTHLY_LIMIT;
        }
        if ("year".equals(granularity)) {
            return YEARLY_LIMIT;
        }
        return DAILY_LIMIT;
    }

    private String key(LocalDateTime t, String granularity) {
        if ("month".equals(granularity)) {
            return String.format("%04d-%02d", t.getYear(), t.getMonthValue());
        }
        if ("year".equals(granularity)) {
            return String.valueOf(t.getYear());
        }
        return t.toLocalDate().toString();
    }

    /** 聚合结果转视图点（含与上一周期的 PSI 环比）。 */
    private List<Point> toPoints(Map<String, long[]> buckets, int limit) {
        List<Point> list = new ArrayList<>();
        Double prevPsi = null;
        int size = buckets.size();
        int from = Math.max(0, size - limit);
        int i = 0;
        for (Map.Entry<String, long[]> e : buckets.entrySet()) {
            if (i++ < from) {
                continue;
            }
            long[] b = e.getValue();
            long total = b[0] + b[1] + b[2];
            double psi = psi(b[0], b[2]);
            Double change = prevPsi == null ? null : round(psi - prevPsi);
            list.add(new Point(e.getKey(), total, b[0], b[1], b[2],
                    round(psi),
                    round(total == 0 ? 0 : b[0] * 100.0 / total),
                    round(total == 0 ? 0 : b[2] * 100.0 / total),
                    change));
            prevPsi = psi;
        }
        return list;
    }

    private static double psi(long good, long bad) {
        long denom = good + bad;
        return denom == 0 ? 0D : (good - bad) * 100.0 / denom;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
