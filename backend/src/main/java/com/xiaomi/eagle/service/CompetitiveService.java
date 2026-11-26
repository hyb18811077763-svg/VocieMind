package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.nlp.TagTaxonomy;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 竞品分析服务 —— 我方 1 款商品 vs 竞品 1 款商品的口碑对比。
 *
 * <p>四块内容对应静态方案：口碑雷达图（维度得分）、维度差距明细、口碑差距变化、重点口碑差异。
 *
 * <p><b>维度口径</b>：以四级标签体系的「二级细分」作为共同维度（性能配置 / 续航充电 / 影像拍照 /
 * 屏幕显示 / 系统软件 / 售后服务 …），双方取样本量都达到下限的维度，最多展示 6 项。
 * <pre>
 * 维度得分 = 该维度正面评论数 ÷ 该维度有效评论数 × 100
 * 问题负面提及率 = 涉及该问题的负面评论数 ÷ 该商品当前维度有效评论数 × 100
 * </pre>
 * 分母为正面＋中性＋负面；样本不足（&lt; MIN_SAMPLE）时不评分，前端显示「样本不足」。
 */
@Service
@RequiredArgsConstructor
public class CompetitiveService {

    /**
     * 维度得分的最低样本量。
     *
     * <p>低于该值显示「样本不足」而不评分。MVP 取 3：单个机型近 30 天样本量有限，
     * 取 5 会让共同维度只剩 3~4 项，低于设计稿要求的 5~6 项。
     */
    private static final int MIN_SAMPLE = 3;
    /** 雷达图最多展示的维度数。 */
    private static final int MAX_DIMS = 6;
    /** 重点差异默认展示的问题数。 */
    private static final int TOP_ISSUES = 3;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MM/dd");

    private final EntityManager entityManager;
    private final CommentQueryBuilder queryBuilder;
    private final com.xiaomi.eagle.repository.ProductRepository products;

    // ------------------------------------------------------------ DTO

    /** 维度得分。 */
    public record DimScore(String name, Double mine, Double other, Double delta,
                           long mineN, long otherN, long minePos, long otherPos, boolean sufficient) {
    }

    /** 概览。 */
    public record Overview(String mineName, String otherName, long mineCount, long otherCount,
                           int commonDims, String startDate, String endDate,
                           List<DimScore> dims, String mainGap) {
    }

    /** 趋势点。 */
    public record TrendPoint(String period, Double mine, Double other, long mineN, long otherN) {
    }

    /** 趋势。 */
    public record Trend(String granularity, String mainGap, Double startDelta, Double lastDelta,
                        Double deltaChange, String startDate, String endDate,
                        List<TrendPoint> points) {
    }

    /** 重点差异。 */
    public record Issue(String issue, Double mineRate, Double otherRate, Double delta,
                        long mineCount, long otherCount, long mineN, long otherN) {
    }

    /** 重点差异结果。 */
    public record Issues(String dim, String mineName, String otherName,
                         long mineN, long otherN, List<Issue> issues) {
    }

    // ------------------------------------------------------------ 维度

    /** 二级细分维度（雷达图的轴）。 */
    public List<Map<String, Object>> dims() {
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            if (seen.add(def.l2())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", def.l2());
                m.put("l1", def.l1());
                list.add(m);
            }
        }
        return list;
    }

    // ------------------------------------------------------------ 概览

    /** 我方 / 竞品在统一时间与渠道下的维度得分对比。 */
    @Transactional(readOnly = true)
    public Overview overview(String mineSku, String otherSku, int days, Long channelId) {
        String[] names = resolveNames(mineSku, otherSku);
        LocalDateTime start = startOf(days);
        LocalDateTime end = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).atStartOfDay().minusNanos(1);

        Side mine = loadSide(mineSku, start, channelId);
        Side other = loadSide(otherSku, start, channelId);

        Map<String, long[]> mineScores = dimScores(mine);
        Map<String, long[]> otherScores = dimScores(other);

        // 双方都有足够样本的维度，按较小样本量降序取前 6
        List<String> common = new ArrayList<>();
        for (String dim : dims().stream().map(d -> (String) d.get("name")).toList()) {
            long[] a = mineScores.get(dim);
            long[] b = otherScores.get(dim);
            if (a != null && b != null && a[0] >= MIN_SAMPLE && b[0] >= MIN_SAMPLE) {
                common.add(dim);
            }
        }
        common.sort(Comparator.comparingLong(d ->
                Math.min(mineScores.get(d)[0], otherScores.get(d)[0])).reversed());
        if (common.size() > MAX_DIMS) {
            common = new ArrayList<>(common.subList(0, MAX_DIMS));
        }

        List<DimScore> dims = new ArrayList<>();
        for (String dim : common) {
            long[] a = mineScores.get(dim);
            long[] b = otherScores.get(dim);
            double ms = score(a[1], a[0]);
            double os = score(b[1], b[0]);
            dims.add(new DimScore(dim, round(ms), round(os), round(ms - os),
                    a[0], b[0], a[1], b[1], true));
        }
        // 主要差距 = 分差绝对值最大的两项
        String mainGap = mainGap(dims);

        return new Overview(names[0], names[1], mine.count, other.count,
                dims.size(), DAY.format(start.toLocalDate()), DAY.format(end.toLocalDate()),
                dims, mainGap);
    }

    // ------------------------------------------------------------ 趋势

    /** 所选维度在统一时间范围内的双方得分折线。 */
    @Transactional(readOnly = true)
    public Trend trend(String mineSku, String otherSku, String dim, int days, Long channelId,
                       String granularity) {
        String[] names = resolveNames(mineSku, otherSku);
        LocalDateTime start = startOf(days);
        LocalDateTime end = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).atStartOfDay().minusNanos(1);
        boolean weekly = granularity == null || granularity.isBlank()
                ? days > 7
                : "week".equalsIgnoreCase(granularity);

        Side mine = loadSide(mineSku, start, channelId);
        Side other = loadSide(otherSku, start, channelId);

        Map<String, long[]> mineByPeriod = periodScores(mine, dim, weekly);
        Map<String, long[]> otherByPeriod = periodScores(other, dim, weekly);

        List<String> periods = new ArrayList<>();
        Set<String> union = new LinkedHashSet<>(mineByPeriod.keySet());
        union.addAll(otherByPeriod.keySet());
        periods.addAll(union);
        periods.sort(weekly ? Comparator.naturalOrder() : Comparator.naturalOrder());

        List<TrendPoint> points = new ArrayList<>();
        for (String p : periods) {
            long[] a = mineByPeriod.getOrDefault(p, new long[]{0, 0});
            long[] b = otherByPeriod.getOrDefault(p, new long[]{0, 0});
            if (a[0] < MIN_SAMPLE || b[0] < MIN_SAMPLE) {
                // 样本不足不评分，前端按空点处理（不连线补零）
                points.add(new TrendPoint(p, null, null, a[0], b[0]));
                continue;
            }
            double ms = score(a[1], a[0]);
            double os = score(b[1], b[0]);
            points.add(new TrendPoint(p, round(ms), round(os), a[0], b[0]));
        }

        Double startDelta = null;
        Double lastDelta = null;
        for (TrendPoint p : points) {
            if (p.mine() == null || p.other() == null) {
                continue;
            }
            if (startDelta == null) {
                startDelta = p.mine() - p.other();
            }
            lastDelta = p.mine() - p.other();
        }
        Double change = (startDelta == null || lastDelta == null) ? null : lastDelta - startDelta;
        String summary = null;
        if (startDelta != null && lastDelta != null) {
            summary = "起始分差 " + round(startDelta) + "分 → 最新分差 " + round(lastDelta) + "分"
                    + " · 绝对差距" + (Math.abs(lastDelta)>Math.abs(startDelta)?"扩大":Math.abs(lastDelta)<Math.abs(startDelta)?"缩小":"持平")
                    + Math.abs(round(Math.abs(lastDelta)-Math.abs(startDelta))) + "分";
        }
        return new Trend(weekly ? "week" : "day", summary,
                startDelta == null ? null : round(startDelta),
                lastDelta == null ? null : round(lastDelta),
                change == null ? null : round(change),
                DAY.format(start.toLocalDate()), DAY.format(end.toLocalDate()), points);
    }

    // ------------------------------------------------------------ 重点差异

    /** 所选维度下负面提及率最高的若干具体问题。 */
    @Transactional(readOnly = true)
    public Issues issues(String mineSku, String otherSku, String dim, int days, Long channelId) {
        String[] names = resolveNames(mineSku, otherSku);
        LocalDateTime start = startOf(days);

        Side mine = loadSide(mineSku, start, channelId);
        Side other = loadSide(otherSku, start, channelId);
        long mineN = mine.count();
        long otherN = other.count();

        // 先用长度 ≥2 的问题词（匹配更准）；一条都没有时再回退到单字词，
        // 否则像「系统软件」这类维度会出现整块空白。
        List<Issue> list = buildIssues(mine, other, dim, mineN, otherN, false);
        if (list.isEmpty()) {
            list = buildIssues(mine, other, dim, mineN, otherN, true);
        }
        // 默认按差距绝对值降序，优先暴露我方更差的问题
        list.sort(Comparator.comparing((Issue i) -> Math.abs(i.delta() == null ? 0 : i.delta())).reversed());
        if (list.size() > TOP_ISSUES) {
            list = new ArrayList<>(list.subList(0, TOP_ISSUES));
        }
        return new Issues(dim, names[0], names[1], mineN, otherN, list);
    }

    /** 按维度统计各问题词的负面提及率。 */
    private List<Issue> buildIssues(Side mine, Side other, String dim,
                                    long mineN, long otherN, boolean allowSingleChar) {
        List<Issue> list = new ArrayList<>();
        for (String word : negativeWords(dim)) {
            if (!allowSingleChar && word.length() < 2) {
                continue; // 单字词（如「卡」）匹配过泛，优先用完整问题词
            }
            long mc = countIssue(mine, dim, word);
            long oc = countIssue(other, dim, word);
            if (mc == 0 && oc == 0) {
                continue;
            }
            double mr = mineN == 0 ? 0 : mc * 100.0 / mineN;
            double orate = otherN == 0 ? 0 : oc * 100.0 / otherN;
            list.add(new Issue(word, round(mr), round(orate), round(mr - orate), mc, oc, mineN, otherN));
        }
        list.sort(Comparator.comparing((Issue i) -> Math.abs(i.delta() == null ? 0 : i.delta())).reversed());
        return list.size() > TOP_ISSUES ? new ArrayList<>(list.subList(0, TOP_ISSUES)) : list;
    }

    // ------------------------------------------------------------ 内部

    /** 一方商品在窗口内的评论。 */
    private record Side(long count, List<Row> rows, Map<Long, Set<String>> dimsByComment) {
    }

    private record Row(Long id, int sentiment, LocalDateTime time, String content) {
    }

    private Side loadSide(String sku, LocalDateTime start, Long channelId) {
        if (sku == null || sku.isBlank()) {
            return new Side(0, List.of(), Map.of());
        }
        StringBuilder jpql = new StringBuilder(
                "select c.id, c.sentiment, c.publishTime, c.content from Comment c " +
                        "where c.sku = :sku and c.publishTime >= :start and c.publishTime < :windowEnd");
        Map<String, Object> params = new HashMap<>();
        params.put("sku", sku.trim());
        params.put("start", start);
        params.put("windowEnd",LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).atStartOfDay());
        if (channelId != null) {
            jpql.append(" and c.channelId = :channelId");
            params.put("channelId", channelId);
        }
        Query q = entityManager.createQuery(jpql.toString());
        params.forEach(q::setParameter);

        List<Row> rows = new ArrayList<>();
        for (Object obj : q.getResultList()) {
            Object[] r = (Object[]) obj;
            rows.add(new Row((Long) r[0], r[1] == null ? 0 : ((Number) r[1]).intValue(),
                    (LocalDateTime) r[2], (String) r[3]));
        }
        if (rows.isEmpty()) {
            return new Side(0, rows, Map.of());
        }

        // 批量取每个评论命中的二级维度
        StringBuilder dq = new StringBuilder(
                "select ct.commentId, t.name from Comment c, CommentTag ct, Tag t " +
                        "where ct.commentId = c.id and t.id = ct.tagId and t.level = 2 " +
                        "and c.sku = :sku and c.publishTime >= :start and c.publishTime < :windowEnd");
        Map<String, Object> dparams = new HashMap<>();
        dparams.put("sku", sku.trim());
        dparams.put("start", start);
        dparams.put("windowEnd",LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).atStartOfDay());
        params.put("windowEnd",LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).atStartOfDay());
        if (channelId != null) {
            dq.append(" and c.channelId = :channelId");
            dparams.put("channelId", channelId);
        }
        Query dq2 = entityManager.createQuery(dq.toString());
        dparams.forEach(dq2::setParameter);
        Map<Long, Set<String>> map = new HashMap<>();
        for (Object obj : dq2.getResultList()) {
            Object[] r = (Object[]) obj;
            map.computeIfAbsent((Long) r[0], k -> new LinkedHashSet<>()).add((String) r[1]);
        }
        return new Side(rows.size(), rows, map);
    }

    /** 每个维度：[有效评论数, 正面评论数]。 */
    private Map<String, long[]> dimScores(Side side) {
        Map<String, long[]> scores = new LinkedHashMap<>();
        for (String dim : dims().stream().map(d -> (String) d.get("name")).toList()) {
            scores.put(dim, new long[]{0, 0});
        }
        for (Row row : side.rows()) {
            Set<String> hit = side.dimsByComment().get(row.id());
            if (hit == null) {
                continue;
            }
            for (String dim : hit) {
                long[] b = scores.computeIfAbsent(dim, k -> new long[]{0, 0});
                b[0]++;
                if (row.sentiment() > 0) {
                    b[1]++;
                }
            }
        }
        return scores;
    }

    /** 按周期聚合某维度的得分。 */
    private Map<String, long[]> periodScores(Side side, String dim, boolean weekly) {
        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (Row row : side.rows()) {
            Set<String> hit = side.dimsByComment().get(row.id());
            if (hit == null || !hit.contains(dim)) {
                continue;
            }
            String key = weekly ? weekKey(row.time()) : row.time().toLocalDate().toString();
            long[] b = buckets.computeIfAbsent(key, k -> new long[]{0, 0});
            b[0]++;
            if (row.sentiment() > 0) {
                b[1]++;
            }
        }
        return buckets;
    }

    /** ISO 周键：2026-W44。 */
    private String weekKey(LocalDateTime t) {
        java.time.temporal.WeekFields wf = java.time.temporal.WeekFields.ISO;
        int week = t.get(wf.weekOfWeekBasedYear());
        int year = t.get(wf.weekBasedYear());
        return String.format("%d-W%02d", year, week);
    }

    private long countInDim(Side side, String dim) {
        long n = 0;
        for (Row row : side.rows()) {
            Set<String> hit = side.dimsByComment().get(row.id());
            if (hit != null && hit.contains(dim)) {
                n++;
            }
        }
        return n;
    }

    /** 负面提及数：在该维度内、情感为负面、正文命中该问题词。 */
    private long countIssue(Side side, String dim, String word) {
        long n = 0;
        for (Row row : side.rows()) {
            if (row.sentiment() >= 0 || row.content() == null || !row.content().contains(word)) {
                continue;
            }
            Set<String> hit = side.dimsByComment().get(row.id());
            if (hit != null && hit.contains(dim)) {
                n++;
            }
        }
        return n;
    }

    /** 某维度下所有三级标签的负向词，作为「具体问题」候选。 */
    private List<String> negativeWords(String dim) {
        List<String> words = new ArrayList<>();
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            if (def.l2().equals(dim)) {
                words.addAll(def.negativeWords());
            }
        }
        return words.stream().distinct().toList();
    }

    /** 展示名直接用标准机型名（sku），与筛选器里的选项一致。 */
    private String[] resolveNames(String mineSku, String otherSku) {
        if(mineSku==null||otherSku==null||mineSku.equals(otherSku)) throw new com.xiaomi.eagle.common.BusinessException("请选择两个不同商品");
        var a=products.findAll().stream().filter(p->mineSku.equals(p.getSku())).findFirst().orElseThrow(()->new com.xiaomi.eagle.common.BusinessException("我方商品不存在"));
        var b=products.findAll().stream().filter(p->otherSku.equals(p.getSku())).findFirst().orElseThrow(()->new com.xiaomi.eagle.common.BusinessException("竞品不存在"));
        var ca=queryBuilder.resolveCategoryIds(a.getCategoryId());
        var cb=queryBuilder.resolveCategoryIds(b.getCategoryId());
        if(!java.util.Objects.equals(a.getCategoryId(),b.getCategoryId()) && !ca.contains(b.getCategoryId()) && !cb.contains(a.getCategoryId())) {
            // Leaf siblings may share one root category; compare that root instead.
            if(!java.util.Objects.equals(queryBuilder.rootCategory(a.getCategoryId()),queryBuilder.rootCategory(b.getCategoryId())))
                throw new com.xiaomi.eagle.common.BusinessException("只能对比同品类商品，请调整选择");
        }
        return new String[]{mineSku, otherSku};
    }

    private LocalDateTime startOf(int days) {
        return LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(Math.max(1,Math.min(days,366))).atStartOfDay();
    }

    private String mainGap(List<DimScore> dims) {
        if (dims.isEmpty()) {
            return null;
        }
        return dims.stream()
                .filter(d -> d.delta() != null)
                .sorted(Comparator.comparingDouble((DimScore d) -> Math.abs(d.delta())).reversed())
                .limit(2)
                .map(d -> d.name() + " " + (d.delta() > 0 ? "+" : "") + round(d.delta()) + "分")
                .reduce((a, b) -> a + "，" + b)
                .orElse(null);
    }

    private double score(long pos, long total) {
        return total == 0 ? 0 : pos * 100.0 / total;
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
