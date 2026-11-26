package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.nlp.TagTaxonomy;
import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.repository.AlertRecordRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预警中心服务 —— 「先看异常，再定优先级」。
 *
 * <p>三块内容：
 * <ol>
 *   <li><b>概览指标</b>：待处理预警、高危需今日跟进、近 7 天差评占比、评论量异常机型。</li>
 *   <li><b>差评问题聚类</b>：近 7 天全部机型的差评按标签归并，附一条代表性观点。</li>
 *   <li><b>预警处置队列</b>：按优先级与触发时间排序，带近 7 日走势。</li>
 * </ol>
 *
 * <p><b>口径</b>：
 * <ul>
 *   <li>差评占比 = 负面评论数 ÷ 有效情感分类评论总数 × 100%，变化用「个百分点」。</li>
 *   <li>评论量异常 = 本窗口日均评论量 ÷ 前一等长窗口日均评论量 ≥ 异常倍数阈值；
 *       前期为 0 时不判定（避免小基数放大）。</li>
 *   <li>阈值集中可配置，未配置前不伪造异常数量。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class WarningCenterService {

    /** 评论量异常的判定倍数。 */
    private static final double VOLUME_ANOMALY_RATIO = 2.5;

    private final EntityManager entityManager;
    private final CommentQueryBuilder queryBuilder;
    private final AlertRecordRepository alertRecordRepository;

    // ------------------------------------------------------------ DTO

    /** 评论量异常机型明细。 */
    public record AnomalyItem(String sku, double ratio, long curTotal, long prevTotal) {
    }

    /** 概览指标。 */
    public record Summary(int pending, int highRisk, int volumeAnomalySkus, Double maxDeviation,
                          long badTotal, Double badRate, Double prevBadRate, Double badRateChange,
                          int days, String startDate, String endDate, String ruleText,
                          List<AnomalyItem> anomalies) {
    }

    /** 聚类里的一条代表性观点。 */
    public record Sample(String sku, String channel, String date, String content) {
    }

    /** 差评问题聚类的一行。 */
    public record ClusterIssue(String issue, long count, Double rate, Sample sample) {
    }

    /** 聚类结果。 */
    public record Cluster(long covered, List<ClusterIssue> issues) {
    }

    /** 处置队列一行。 */
    public record QueueItem(Long id, String priority, String type, String target, String rule,
                            String triggeredAt, String currentValue, String status,
                            List<Long> spark) {
    }

    // ------------------------------------------------------------ 概览

    /** 预警中心顶部四张卡。 */
    @Transactional(readOnly = true)
    public Summary summary(MetricQuery query, int days) {
        int window = Math.max(days, 1);
        LocalDate today = LocalDate.now();
        LocalDate curStart = today.minusDays(window - 1);
        LocalDate prevStart = curStart.minusDays(window);

        List<AlertRecord> all = alertRecordRepository.findAll();
        int pending = (int) all.stream().filter(r -> "NEW".equals(r.getStatus())).count();
        int highRisk = (int) all.stream()
                .filter(r -> "NEW".equals(r.getStatus()) && "HIGH".equals(r.getLevel())).count();

        // 差评占比（本期 vs 上期）
        Map<String, long[]> cur = sentimentWindow(query, curStart, today);
        Map<String, long[]> prev = sentimentWindow(query, prevStart, curStart.minusDays(1));
        long[] cs = sum(cur);
        long[] ps = sum(prev);
        Double curRate = cs[0] == 0 ? null : round(cs[2] * 100.0 / cs[0]);
        Double prevRate = ps[0] == 0 ? null : round(ps[2] * 100.0 / ps[0]);
        Double change = (curRate == null || prevRate == null) ? null : round(curRate - prevRate);

        // 评论量异常机型
        List<AnomalyItem> anomalies = volumeAnomalies(query, curStart, today, prevStart, curStart.minusDays(1));
        double maxDev = anomalies.stream().mapToDouble(AnomalyItem::ratio).max().orElse(0);

        return new Summary(pending, highRisk, anomalies.size(),
                Math.round(maxDev * 10.0) / 10.0,
                cs[2], curRate, prevRate, change,
                window, curStart.toString(), today.toString(),
                String.format("本窗口日均评论量 ÷ 上一同长窗口 ≥ %.1f 倍判定为评论量异常；上期为 0 不判定", VOLUME_ANOMALY_RATIO),
                anomalies);
    }

    // ------------------------------------------------------------ 聚类

    /** 近 N 天差评按标签归并（同一评论可命中多个标签）。 */
    @Transactional(readOnly = true)
    public Cluster cluster(MetricQuery query, int days) {
        int window = Math.max(days, 1);
        LocalDate today = LocalDate.now();
        LocalDate curStart = today.minusDays(window - 1);

        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(withoutDates(query), params);

        String jpql = "select c.sku, c.publishTime, t.name, c.content, c.source from " +
                "Comment c, CommentTag ct, Tag t " +
                "where ct.commentId = c.id and t.id = ct.tagId and t.level = 3 " +
                "and c.sentiment < 0 and c.publishTime >= :from and c.publishTime <= :to and (" + where + ")";
        Map<String, Object> all = new HashMap<>(params);
        all.put("from", curStart.atStartOfDay());
        all.put("to", today.atTime(23, 59, 59));
        Query q = entityManager.createQuery(jpql);
        all.forEach(q::setParameter);

        Map<String, long[]> counts = new LinkedHashMap<>();
        Map<String, Sample> samples = new LinkedHashMap<>();
        Map<String, Integer> samplePos = new HashMap<>();
        long covered = 0;
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            covered++;
            String issue = (String) row[2];
            long[] b = counts.computeIfAbsent(issue, k -> new long[1]);
            b[0]++;
            String content = row[3] == null ? "" : (String) row[3];
            // 代表观点选「关键词出现最靠前」的那条，避免截断后看不出与该问题的关联
            int pos = firstKeywordPos(issue, content);
            int best = samplePos.getOrDefault(issue, Integer.MAX_VALUE);
            if (pos >= 0 && pos < best) {
                samplePos.put(issue, pos);
                samples.put(issue, new Sample(
                        row[0] == null ? "—" : (String) row[0],
                        row[4] == null ? "—" : (String) row[4],
                        row[1] == null ? "—" : row[1].toString().substring(0, 10),
                        truncateAround(content, pos, 60)));
            } else if (!samples.containsKey(issue)) {
                samples.put(issue, new Sample(
                        row[0] == null ? "—" : (String) row[0],
                        row[4] == null ? "—" : (String) row[4],
                        row[1] == null ? "—" : row[1].toString().substring(0, 10),
                        truncate(content, 60)));
            }
        }

        List<ClusterIssue> issues = new ArrayList<>();
        for (Map.Entry<String, long[]> e : counts.entrySet()) {
            long n = e.getValue()[0];
            issues.add(new ClusterIssue(e.getKey(), n,
                    covered == 0 ? null : round(n * 100.0 / covered),
                    samples.get(e.getKey())));
        }
        issues.sort(Comparator.comparingLong(ClusterIssue::count).reversed());
        if (issues.size() > 6) {
            issues = new ArrayList<>(issues.subList(0, 6));
        }
        return new Cluster(covered, issues);
    }

    // ------------------------------------------------------------ 处置队列

    /** 预警处置队列，按优先级与触发时间排序。 */
    @Transactional(readOnly = true)
    public List<QueueItem> queue(MetricQuery query, int days, String status) {
        int window = Math.max(days, 1);
        LocalDate today = LocalDate.now();
        LocalDate curStart = today.minusDays(window - 1);

        List<AlertRecord> records = alertRecordRepository.findAll();
        List<QueueItem> items = new ArrayList<>();
        for (AlertRecord r : records) {
            if (status != null && !status.isBlank() && !status.equalsIgnoreCase(r.getStatus())) {
                continue;
            }
            List<Long> spark = "SKU".equalsIgnoreCase(r.getDimension())
                    ? dailyNegative(r.getTargetName(), curStart, today)
                    : List.of();
            items.add(new QueueItem(
                    r.getId(),
                    levelText(r.getLevel()),
                    r.getRuleName(),
                    r.getTargetName(),
                    r.getMessage(),
                    r.getCreatedAt() == null ? "—" : r.getCreatedAt().toString().replace('T', ' ').substring(0, 16),
                    formatValue(r.getMetricValue(), r.getMetricName()),
                    statusText(r.getStatus()),
                    spark));
        }
        items.sort(Comparator
                .comparingInt((QueueItem i) -> priorityRank(i.priority()))
                .thenComparing(QueueItem::triggeredAt, Comparator.reverseOrder()));
        return items;
    }

    // ------------------------------------------------------------ 内部

    /** 窗口内每日 [总数, 正面, 负面]。 */
    private Map<String, long[]> sentimentWindow(MetricQuery query, LocalDate start, LocalDate end) {
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(withoutDates(query), params);
        Query q = entityManager.createQuery(
                "select c.publishTime, c.sentiment from Comment c where " + where
                        + " and c.publishTime >= :from and c.publishTime <= :to");
        Map<String, Object> all = new HashMap<>(params);
        all.put("from", start.atStartOfDay());
        all.put("to", end.atTime(23, 59, 59));
        all.forEach(q::setParameter);

        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            LocalDateTime time = (LocalDateTime) row[0];
            int s = row[1] == null ? 0 : ((Number) row[1]).intValue();
            long[] b = buckets.computeIfAbsent(time.toLocalDate().toString(), k -> new long[3]);
            b[0]++;
            if (s > 0) {
                b[1]++;
            } else if (s < 0) {
                b[2]++;
            }
        }
        return buckets;
    }

    /** 评论量异常机型明细，按偏离倍数降序。 */
    private List<AnomalyItem> volumeAnomalies(MetricQuery query, LocalDate curStart, LocalDate curEnd,
                                              LocalDate prevStart, LocalDate prevEnd) {
        Map<String, Long> cur = dailyVolume(query, curStart, curEnd);
        Map<String, Long> prev = dailyVolume(query, prevStart, prevEnd);
        int curDays = (int) java.time.temporal.ChronoUnit.DAYS.between(curStart, curEnd) + 1;
        int prevDays = (int) java.time.temporal.ChronoUnit.DAYS.between(prevStart, prevEnd) + 1;

        List<AnomalyItem> list = new ArrayList<>();
        for (Map.Entry<String, Long> e : cur.entrySet()) {
            long p = prev.getOrDefault(e.getKey(), 0L);
            if (p <= 0) {
                continue; // 上期为 0 不判定，避免小基数放大
            }
            double curAvg = e.getValue() / (double) curDays;
            double prevAvg = p / (double) prevDays;
            if (prevAvg <= 0) {
                continue;
            }
            double ratio = curAvg / prevAvg;
            if (ratio >= VOLUME_ANOMALY_RATIO) {
                list.add(new AnomalyItem(e.getKey(), Math.round(ratio * 10.0) / 10.0, e.getValue(), p));
            }
        }
        list.sort(Comparator.comparingDouble(AnomalyItem::ratio).reversed());
        if (list.size() > 8) {
            list = new ArrayList<>(list.subList(0, 8));
        }
        return list;
    }

    /** 窗口内每机型评论总量。 */
    private Map<String, Long> dailyVolume(MetricQuery query, LocalDate start, LocalDate end) {
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(withoutDates(query), params);
        Query q = entityManager.createQuery(
                "select c.sku, count(c.id) from Comment c where " + where
                        + " and c.publishTime >= :from and c.publishTime <= :to group by c.sku");
        Map<String, Object> all = new HashMap<>(params);
        all.put("from", start.atStartOfDay());
        all.put("to", end.atTime(23, 59, 59));
        all.forEach(q::setParameter);
        Map<String, Long> map = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            map.put(row[0] == null ? "—" : (String) row[0], ((Number) row[1]).longValue());
        }
        return map;
    }

    /** 某机型窗口内每日差评数（走势图），按日聚合后补齐空白天。 */
    private List<Long> dailyNegative(String sku, LocalDate start, LocalDate end) {
        if (sku == null || sku.isBlank()) {
            return List.of();
        }
        Query day = entityManager.createQuery(
                "select function('formatDateTime', c.publishTime, 'yyyy-MM-dd'), count(c.id) from Comment c " +
                        "where c.sku = :sku and c.sentiment < 0 " +
                        "and c.publishTime >= :from and c.publishTime <= :to " +
                        "group by function('formatDateTime', c.publishTime, 'yyyy-MM-dd')");
        day.setParameter("sku", sku);
        day.setParameter("from", start.atStartOfDay());
        day.setParameter("to", end.atTime(23, 59, 59));
        Map<String, Long> map = new HashMap<>();
        for (Object obj : day.getResultList()) {
            Object[] row = (Object[]) obj;
            map.put((String) row[0], ((Number) row[1]).longValue());
        }
        List<Long> spark = new ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            spark.add(map.getOrDefault(d.toString(), 0L));
        }
        return spark;
    }

    private long[] sum(Map<String, long[]> map) {
        long[] s = new long[3];
        for (long[] b : map.values()) {
            s[0] += b[0];
            s[1] += b[1];
            s[2] += b[2];
        }
        return s;
    }

    private String levelText(String level) {
        if ("HIGH".equalsIgnoreCase(level)) {
            return "高危";
        }
        if ("MEDIUM".equalsIgnoreCase(level)) {
            return "中危";
        }
        return "低";
    }

    private int priorityRank(String priority) {
        if ("高危".equals(priority)) {
            return 0;
        }
        if ("中危".equals(priority)) {
            return 1;
        }
        return 2;
    }

    private String statusText(String status) {
        if ("NEW".equalsIgnoreCase(status)) {
            return "待核查";
        }
        if ("ACK".equalsIgnoreCase(status)) {
            return "处理中";
        }
        if ("CONFIRMED".equalsIgnoreCase(status)) {
            return "已确认";
        }
        return "已关闭";
    }

    private String formatValue(Double value, String metric) {
        if (value == null) {
            return "—";
        }
        if (metric != null && metric.toLowerCase().contains("rate")) {
            return String.format("%.2f%%", value);
        }
        if (metric != null && metric.toLowerCase().contains("psi")) {
            return String.format("%.1f", value);
        }
        return String.format("%.0f", value);
    }

    /** 该问题的关键词在正文里最早出现的位置；找不到返回 -1。 */
    private int firstKeywordPos(String issue, String content) {
        if (content == null || content.isEmpty()) {
            return -1;
        }
        int best = -1;
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            if (!def.l3().equals(issue)) {
                continue;
            }
            for (String w : def.negativeWords()) {
                int i = content.indexOf(w);
                if (i >= 0 && (best < 0 || i < best)) {
                    best = i;
                }
            }
            for (String w : def.positiveWords()) {
                int i = content.indexOf(w);
                if (i >= 0 && (best < 0 || i < best)) {
                    best = i;
                }
            }
        }
        return best;
    }

    /** 以关键词位置为中心截断，保证看到关键词本身。 */
    private String truncateAround(String s, int pos, int max) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("\s+", " ").trim();
        if (pos < 0 || clean.length() <= max) {
            return truncate(clean, max);
        }
        int from = Math.max(0, pos - 16);
        int to = Math.min(clean.length(), from + max);
        return (from > 0 ? "…" : "") + clean.substring(from, to) + (to < clean.length() ? "…" : "");
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String clean = s.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    /** 去掉日期条件，本服务自己按窗口过滤。 */
    private MetricQuery withoutDates(MetricQuery query) {
        MetricQuery copy = new MetricQuery();
        if (query == null) {
            return copy;
        }
        copy.setCategoryId(query.getCategoryId());
        copy.setBrandId(query.getBrandId());
        copy.setProductId(query.getProductId());
        copy.setSku(query.getSku());
        copy.setChannelId(query.getChannelId());
        return copy;
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
