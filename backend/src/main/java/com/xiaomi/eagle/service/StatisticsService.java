package com.xiaomi.eagle.service;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.platform.PlatformProperties;
import com.xiaomi.eagle.platform.cleaned.CleanedStatsPort;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 统计聚合服务 —— 对应「鹰眼平台查搜索引擎聚合 → 算情感指数 → 画趋势」。
 *
 * <p>原项目用 ES aggregation 做倒排 + 桶统计；MVP 在 H2/MySQL 上用等价聚合查询实现，
 * 口径完全一致（PSI 分母不含中评），后续把本类换成 ES client 即可。
 */
@Service
@RequiredArgsConstructor
public class StatisticsService {

    private final EntityManager entityManager;
    private final CommentQueryBuilder queryBuilder;
    private final CategoryRepository categoryRepository;
    private final ChannelRepository channelRepository;
    private final TagRepository tagRepository;
    private final org.springframework.beans.factory.ObjectProvider<EsReviewSearchPort> esPortProvider;

    private EsReviewSearchPort es() {
        return esPortProvider.getIfAvailable();
    }

    /** 看板/日报/问答/预警里，当前来源是否已经切到 ES。 */
    private boolean esRead() {
        EsReviewSearchPort port = es();
        return port != null && port.active();
    }
    private final ProductRepository productRepository;
    /** 清洗库只读统计端口；只有 eagle.platform.cleaned-db.stats-source=mysql 时才会被调用 */
    private final CleanedStatsPort cleanedStatsPort;
    private final PlatformProperties platformProperties;

    // ------------------------------------------------------------------ 概览

    @Transactional(readOnly = true)
    public ViewModels.Overview overview(MetricQuery query) {
        if (esRead()) {
            return es().overview(query);
        }
        if (cleanedStats()) {
            ensureCleanedFilters(query);
            return cleanedStatsPort.overview(query == null ? null : query.getStartDate(),
                    query == null ? null : query.getEndDate(),
                    cleanedSku(query), cleanedCategory(query));
        }
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Map<Integer, Long> counts = countBySentiment(where, params);

        long good = counts.getOrDefault(1, 0L);
        long mid = counts.getOrDefault(0, 0L);
        long bad = counts.getOrDefault(-1, 0L);
        long total = good + mid + bad;

        long append = countAppend(where, params);
        Double psi = Metrics.psi(good, bad);

        // 行业均值：同筛选范围内各机型 PSI 的平均
        Double industry = industryAvgPsi(where, params);

        // 环比：与上一等长周期对比
        Double prevPsi = null;
        Double volumeChange = null;
        Double psiChange = null;
        MetricQuery prev = shift(query, query == null ? 1 : query.getCompareWindows());
        if (prev != null) {
            Map<String, Object> pp = queryBuilder.newParams();
            String pw = queryBuilder.where(prev, pp);
            Map<Integer, Long> pc = countBySentiment(pw, pp);
            long pg = pc.getOrDefault(1, 0L);
            long pb = pc.getOrDefault(-1, 0L);
            long pTotal = pc.values().stream().mapToLong(Long::longValue).sum();
            prevPsi = Metrics.psi(pg, pb);
            if (psi != null && prevPsi != null) {
                psiChange = Metrics.scale2(psi - prevPsi);
            }
            if (pTotal > 0) {
                volumeChange = Metrics.rate(total - pTotal, pTotal);
            }
        }

        return ViewModels.Overview.builder()
                .totalComments(total)
                .goodCount(good)
                .midCount(mid)
                .badCount(bad)
                .psi(psi)
                .goodRate(Metrics.rate(good, total))
                .badRate(Metrics.rate(bad, total))
                .appendCount(append)
                .industryAvgPsi(industry)
                .prevPsi(prevPsi)
                .psiChange(psiChange)
                .volumeChange(volumeChange)
                .build();
    }

    // ------------------------------------------------------------------ 趋势

    @Transactional(readOnly = true)
    public List<ViewModels.TrendPoint> trend(MetricQuery query) {
        if (esRead()) {
            return es().trend(query);
        }
        if (cleanedStats()) {
            ensureCleanedFilters(query);
            return cleanedStatsPort.trend(query == null ? null : query.getStartDate(),
                    query == null ? null : query.getEndDate(),
                    cleanedSku(query), cleanedCategory(query),
                    query == null ? null : query.getPeriod(),
                    query == null ? null : query.getPeriods());
        }
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Query q = entityManager.createQuery(
                "select c.publishTime, c.sentiment from Comment c where " + where);
        applyParams(q, params);
        List<?> rows = q.getResultList();

        String period = query == null || query.getPeriod() == null ? "day" : query.getPeriod();
        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (Object obj : rows) {
            Object[] row = (Object[]) obj;
            LocalDateTime time = (LocalDateTime) row[0];
            int sentiment = ((Number) row[1]).intValue();
            String key = periodKey(time, period);
            long[] b = buckets.computeIfAbsent(key, k -> new long[3]);
            if (sentiment > 0) {
                b[0]++;
            } else if (sentiment < 0) {
                b[2]++;
            } else {
                b[1]++;
            }
        }

        List<String> keys = fillTrendKeys(query, buckets);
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

    // ------------------------------------------------------------------ 排行

    @Transactional(readOnly = true)
    public List<ViewModels.RankItem> skuRanking(MetricQuery query, int limit) {
        if (esRead()) {
            return es().skuRanking(query, limit);
        }
        if (cleanedStats()) {
            ensureCleanedFilters(query);
            return cleanedStatsPort.skuRanking(query == null ? null : query.getStartDate(),
                    query == null ? null : query.getEndDate(), cleanedCategory(query), limit);
        }
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Query q = entityManager.createQuery(
                "select c.sku, c.sentiment, count(c) from Comment c where " + where
                        + " and c.sku is not null group by c.sku, c.sentiment");
        applyParams(q, params);
        Map<String, long[]> grouped = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            String sku = (String) row[0];
            int sentiment = ((Number) row[1]).intValue();
            long cnt = ((Number) row[2]).longValue();
            long[] b = grouped.computeIfAbsent(sku, k -> new long[3]);
            if (sentiment > 0) {
                b[0] += cnt;
            } else if (sentiment < 0) {
                b[2] += cnt;
            } else {
                b[1] += cnt;
            }
        }
        return toRank(grouped, limit);
    }

    @Transactional(readOnly = true)
    public List<ViewModels.RankItem> categoryRanking(MetricQuery query, int limit) {
        if (cleanedStats()) {
            ensureCleanedFilters(query);
            return cleanedStatsPort.categoryRanking(query == null ? null : query.getStartDate(),
                    query == null ? null : query.getEndDate(), cleanedSku(query), limit);
        }
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Query q = entityManager.createQuery(
                "select c.categoryId, c.sentiment, count(c) from Comment c where " + where
                        + " and c.categoryId is not null group by c.categoryId, c.sentiment");
        applyParams(q, params);
        Map<Long, String> names = new LinkedHashMap<>();
        for (Category c : categoryRepository.findAll()) {
            names.put(c.getId(), c.getName());
        }
        Map<String, long[]> grouped = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            Long cid = ((Number) row[0]).longValue();
            String name = names.getOrDefault(cid, "未知品类");
            int sentiment = ((Number) row[1]).intValue();
            long cnt = ((Number) row[2]).longValue();
            long[] b = grouped.computeIfAbsent(name, k -> new long[3]);
            if (sentiment > 0) {
                b[0] += cnt;
            } else if (sentiment < 0) {
                b[2] += cnt;
            } else {
                b[1] += cnt;
            }
        }
        return toRank(grouped, limit);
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
        items.sort(Comparator.comparing(ViewModels.RankItem::getPsi, Comparator.nullsLast(Comparator.reverseOrder())));
        for (int i = 0; i < items.size(); i++) {
            items.get(i).setRank(i + 1);
        }
        return items.size() > limit ? items.subList(0, limit) : items;
    }

    // ------------------------------------------------------------------ 模块占比

    @Transactional(readOnly = true)
    public List<ViewModels.ModuleRatio> moduleRatio(MetricQuery query) {
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        long denominator = countBySentiment(where, params).values().stream().mapToLong(Long::longValue).sum();
        Map<Long, Tag> tagMap = loadTags();
        Map<String, long[]> grouped = new LinkedHashMap<>();
        Map<String, java.util.Set<Long>> seen = new LinkedHashMap<>();
        Query q = entityManager.createQuery(
                "select c, t from CommentTag ct, Comment c, Tag t"
                        + " where ct.commentId = c.id and t.id = ct.tagId and " + where);
        applyParams(q, params);
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            Comment comment = (Comment) row[0];
            Tag leaf = (Tag) row[1];
            Tag module = ancestorAtLevel(leaf, tagMap, 1);
            if (module == null) {
                continue;
            }
            java.util.Set<Long> commentIds = seen.computeIfAbsent(module.getName(), k -> new java.util.HashSet<>());
            if (!commentIds.add(comment.getId())) {
                continue;
            }
            long[] b = grouped.computeIfAbsent(module.getName(), k -> new long[3]);
            int sentiment = comment.getSentiment() == null ? 0 : comment.getSentiment();
            if (sentiment > 0) {
                b[0]++;
            } else if (sentiment < 0) {
                b[2]++;
            } else {
                b[1]++;
            }
        }
        List<ViewModels.ModuleRatio> list = new ArrayList<>();
        grouped.forEach((module, b) -> {
            long total = b[0] + b[1] + b[2];
            list.add(ViewModels.ModuleRatio.builder()
                    .module(module)
                    .goodCount(b[0])
                    .midCount(b[1])
                    .badCount(b[2])
                    .total(total)
                    .ratio(denominator == 0 ? null : Metrics.rate(total, denominator))
                    .build());
        });
        list.sort(Comparator.comparing(ViewModels.ModuleRatio::getTotal).reversed());
        return list;
    }

    // ------------------------------------------------------------------ 聚焦点

    @Transactional(readOnly = true)
    public List<ViewModels.FocusPoint> focusPoints(MetricQuery query, int limit) {
        if (esRead()) {
            return es().focusPoints(query, limit);
        }
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Map<Long, Tag> tagMap = loadTags();
        Map<Long, java.util.Set<Long>> hits = new LinkedHashMap<>();
        Map<Long, java.util.Set<Long>> negatives = new LinkedHashMap<>();
        Query q = entityManager.createQuery(
                "select c, t from CommentTag ct, Comment c, Tag t"
                        + " where ct.commentId = c.id and t.id = ct.tagId and " + where
                        + " and t.level = 4");
        applyParams(q, params);
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            Comment comment = (Comment) row[0];
            Tag leaf = (Tag) row[1];
            hits.computeIfAbsent(leaf.getId(), k -> new java.util.HashSet<>()).add(comment.getId());
            if ("NEGATIVE".equalsIgnoreCase(leaf.getPolarity())) {
                negatives.computeIfAbsent(leaf.getId(), k -> new java.util.HashSet<>()).add(comment.getId());
            }
        }
        List<ViewModels.FocusPoint> list = new ArrayList<>();
        hits.forEach((tid, comments) -> {
            Tag t = tagMap.get(tid);
            if (t == null) {
                return;
            }
            long cnt = comments.size();
            long neg = negatives.getOrDefault(tid, java.util.Set.of()).size();
            list.add(ViewModels.FocusPoint.builder()
                    .tagId(t.getId())
                    .tagName(t.getName())
                    .tagPath(tagPath(t, tagMap))
                    .level(t.getLevel())
                    .total(cnt)
                    .negativeCount(neg)
                    .ratio(Metrics.rate(cnt, hits.values().stream().mapToLong(java.util.Set::size).sum()))
                    .negativeRatio(Metrics.rate(neg, cnt))
                    .build());
        });
        list.sort(Comparator.comparing(ViewModels.FocusPoint::getTotal).reversed());
        return list.size() > limit ? list.subList(0, limit) : list;
    }

    /** 标签全路径：一级 / 二级 / 三级 / 四级。 */
    private String tagPath(Tag tag, Map<Long, Tag> tagMap) {
        List<String> path = new ArrayList<>();
        Tag cur = tag;
        int guard = 0;
        while (cur != null && guard++ < 10) {
            path.add(0, cur.getName());
            cur = cur.getParentId() == null ? null : tagMap.get(cur.getParentId());
        }
        return String.join(" / ", path);
    }

    // ------------------------------------------------------------------ 标签树

    @Transactional(readOnly = true)
    public List<ViewModels.TagNode> tagTree(MetricQuery query) {
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Query q = entityManager.createQuery(
                "select t.id, t.name, t.level, t.parentId, count(ct) from CommentTag ct, Comment c, Tag t"
                        + " where ct.commentId = c.id and t.id = ct.tagId and " + where
                        + " group by t.id, t.name, t.level, t.parentId");
        applyParams(q, params);

        Map<Long, Tag> tagMap = new LinkedHashMap<>();
        for (Tag t : tagRepository.findAll()) {
            tagMap.put(t.getId(), t);
        }
        Map<Long, Long> counts = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            counts.put(((Number) row[0]).longValue(), ((Number) row[4]).longValue());
        }

        Map<Long, List<Tag>> children = new LinkedHashMap<>();
        for (Tag t : tagMap.values()) {
            children.computeIfAbsent(t.getParentId() == null ? -1L : t.getParentId(),
                    k -> new ArrayList<>()).add(t);
        }
        List<ViewModels.TagNode> roots = new ArrayList<>();
        for (Tag t : children.getOrDefault(-1L, List.of())) {
            roots.add(buildNode(t, children, counts));
        }
        roots.sort(Comparator.comparingLong(n -> -sum(n)));
        return roots;
    }

    private ViewModels.TagNode buildNode(Tag t, Map<Long, List<Tag>> children, Map<Long, Long> counts) {
        List<ViewModels.TagNode> kids = new ArrayList<>();
        for (Tag c : children.getOrDefault(t.getId(), List.of())) {
            kids.add(buildNode(c, children, counts));
        }
        kids.sort(Comparator.comparingLong(n -> -sum(n)));
        return ViewModels.TagNode.builder()
                .name(t.getName())
                .value(counts.getOrDefault(t.getId(), 0L))
                .children(kids.isEmpty() ? null : kids)
                .build();
    }

    private long sum(ViewModels.TagNode n) {
        long s = n.getValue() == null ? 0 : n.getValue();
        if (n.getChildren() != null) {
            for (ViewModels.TagNode c : n.getChildren()) {
                s += sum(c);
            }
        }
        return s;
    }

    // ------------------------------------------------------------------ 渠道对比

    @Transactional(readOnly = true)
    public List<ViewModels.ChannelCompare> channelCompare(MetricQuery query) {
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(query, params);
        Query q = entityManager.createQuery(
                "select c.channelId, c.sentiment, count(c) from Comment c where " + where
                        + " and c.channelId is not null group by c.channelId, c.sentiment");
        applyParams(q, params);
        Map<Long, String> names = new LinkedHashMap<>();
        for (Channel c : channelRepository.findAll()) {
            names.put(c.getId(), c.getName());
        }
        Map<String, long[]> grouped = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            Long cid = ((Number) row[0]).longValue();
            String name = names.getOrDefault(cid, "未知渠道");
            int sentiment = ((Number) row[1]).intValue();
            long cnt = ((Number) row[2]).longValue();
            long[] b = grouped.computeIfAbsent(name, k -> new long[3]);
            if (sentiment > 0) {
                b[0] += cnt;
            } else if (sentiment < 0) {
                b[2] += cnt;
            } else {
                b[1] += cnt;
            }
        }
        List<ViewModels.ChannelCompare> list = new ArrayList<>();
        grouped.forEach((name, b) -> {
            long total = b[0] + b[1] + b[2];
            list.add(ViewModels.ChannelCompare.builder()
                    .channel(name)
                    .total(total)
                    .psi(Metrics.psi(b[0], b[2]))
                    .goodRate(Metrics.rate(b[0], total))
                    .badRate(Metrics.rate(b[2], total))
                    .build());
        });
        list.sort(Comparator.comparing(ViewModels.ChannelCompare::getTotal).reversed());
        return list;
    }

    // ------------------------------------------------------------------ 内部工具

    private Map<Integer, Long> countBySentiment(String where, Map<String, Object> params) {
        Query q = entityManager.createQuery(
                "select c.sentiment, count(c) from Comment c where " + where + " group by c.sentiment");
        applyParams(q, params);
        Map<Integer, Long> map = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            map.put(((Number) row[0]).intValue(), ((Number) row[1]).longValue());
        }
        return map;
    }

    private long countAppend(String where, Map<String, Object> params) {
        Query q = entityManager.createQuery(
                "select count(c) from Comment c where " + where + " and c.appended = true");
        applyParams(q, params);
        Object r = q.getSingleResult();
        return r == null ? 0 : ((Number) r).longValue();
    }

    /** 样本汇总 PSI：按全样本先合计数再计算，不平均各 SKU 的 PSI。 */
    private Double industryAvgPsi(String where, Map<String, Object> params) {
        Map<Integer, Long> counts = countBySentiment(where, params);
        return Metrics.psi(counts.getOrDefault(1, 0L), counts.getOrDefault(-1, 0L));
    }

    private Map<Long, Tag> loadTags() {
        Map<Long, Tag> tagMap = new LinkedHashMap<>();
        for (Tag t : tagRepository.findAll()) {
            tagMap.put(t.getId(), t);
        }
        return tagMap;
    }

    private Tag ancestorAtLevel(Tag tag, Map<Long, Tag> tagMap, int level) {
        Tag cur = tag;
        int guard = 0;
        while (cur != null && guard++ < 10) {
            if (cur.getLevel() != null && cur.getLevel() == level) {
                return cur;
            }
            cur = cur.getParentId() == null ? null : tagMap.get(cur.getParentId());
        }
        return null;
    }

    /** 按起止日期补齐空桶，避免缺口被连成连续趋势。 */
    private List<String> fillTrendKeys(MetricQuery query, Map<String, long[]> buckets) {
        String period = query == null || query.getPeriod() == null ? "day" : query.getPeriod();
        if (query != null && query.getStartDate() != null && query.getEndDate() != null) {
            List<String> keys = new ArrayList<>();
            if ("month".equalsIgnoreCase(period)) {
                YearMonth start = YearMonth.from(query.getStartDate());
                YearMonth end = YearMonth.from(query.getEndDate());
                for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
                    keys.add(m.toString());
                }
            } else if ("week".equalsIgnoreCase(period)) {
                LocalDate d = query.getStartDate();
                java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
                while (!d.isAfter(query.getEndDate())) {
                    set.add(periodKey(d.atStartOfDay(), period));
                    d = d.plusDays(1);
                }
                keys.addAll(set);
            } else {
                LocalDate d = query.getStartDate();
                while (!d.isAfter(query.getEndDate())) {
                    keys.add(d.toString());
                    d = d.plusDays(1);
                }
            }
            return keys;
        }
        int limit = query == null || query.getPeriods() == null ? 30 : query.getPeriods();
        List<String> keys = new ArrayList<>(buckets.keySet());
        keys.sort(Comparator.naturalOrder());
        if (keys.size() > limit) {
            keys = keys.subList(keys.size() - limit, keys.size());
        }
        return keys;
    }

    private void applyParams(Query q, Map<String, Object> params) {
        params.forEach(q::setParameter);
    }

    // ------------------------------------------------------------------ 清洗库只读统计开关

    /**
     * 统计取数来源：默认 h2。只有显式配成 mysql 才改读清洗库；
     * 配了其它值时直接报业务错误，避免「以为切了库但其实还是 H2」。
     */
    private String statsSource() {
        String raw = platformProperties.getCleanedDb() == null
                ? null : platformProperties.getCleanedDb().getStatsSource();
        if (!StringUtils.hasText(raw)) {
            return "h2";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!"h2".equals(value) && !"mysql".equals(value)) {
            throw new BusinessException("eagle.platform.cleaned-db.stats-source 只能是 h2 或 mysql，当前为：" + raw);
        }
        return value;
    }

    private boolean cleanedStats() {
        return "mysql".equals(statsSource());
    }

    /**
     * 清洗库只有「日 / SKU / 品类」三个维度，评论级筛选无法等价翻译。
     * 这些条件下直接报错，不返回另一套口径的数字。
     */
    private void ensureCleanedFilters(MetricQuery q) {
        if (q == null) {
            return;
        }
        if (StringUtils.hasText(q.getKeyword())) {
            throw new BusinessException("清洗库统计模式暂不支持关键词筛选；评论正文仍在 MVP 演示库，请用 /api/search/comments");
        }
        if (q.getTagId() != null) {
            throw new BusinessException("清洗库统计模式暂不支持标签筛选（正式库无按条标签）");
        }
        if (q.getSentiment() != null) {
            throw new BusinessException("清洗库统计模式暂不支持情感筛选（正式库无按条情感）");
        }
        if (q.getChannelId() != null) {
            throw new BusinessException("清洗库统计模式只取 channel=ALL，暂不支持渠道筛选");
        }
        if (q.getBrandId() != null) {
            throw new BusinessException("清洗库统计模式暂不支持品牌筛选（可按商品或品类筛）");
        }
    }

    /** 商品筛选：productId 用 H2 映射到中文 SKU 名，sku 原样传给清洗库（支持中文名或标准 ID）。 */
    private String cleanedSku(MetricQuery q) {
        if (q == null) {
            return null;
        }
        if (q.getProductId() != null) {
            return productRepository.findById(q.getProductId())
                    .map(Product::getSku)
                    .orElseThrow(() -> new BusinessException("商品不存在：" + q.getProductId()));
        }
        return StringUtils.hasText(q.getSku()) ? q.getSku().trim() : null;
    }

    /** 品类筛选：categoryId 用 H2 映射到中文品类名，清洗库再按名称下钻子品类。 */
    private String cleanedCategory(MetricQuery q) {
        if (q == null || q.getCategoryId() == null) {
            return null;
        }
        return categoryRepository.findById(q.getCategoryId())
                .map(Category::getName)
                .orElseThrow(() -> new BusinessException("品类不存在：" + q.getCategoryId()));
    }

    /** 兼容旧测试与调用方的展示口径包装。 */
    public static Double psi(long good, long bad) {
        return Metrics.psi(good, bad);
    }

    private String periodKey(LocalDateTime t, String period) {
        if ("week".equalsIgnoreCase(period)) {
            java.time.temporal.WeekFields wf = java.time.temporal.WeekFields.ISO;
            return t.get(java.time.temporal.WeekFields.ISO.weekBasedYear()) + ""
                    + "-W" + String.format("%02d", t.get(wf.weekOfWeekBasedYear()));
        }
        if ("month".equalsIgnoreCase(period)) {
            return YearMonth.from(t).toString();
        }
        return t.toLocalDate().toString();
    }

    /** 环比：把时间窗整体向前平移 n 个窗口。 */
    private MetricQuery shift(MetricQuery q, int windows) {
        if (q == null || q.getStartDate() == null || q.getEndDate() == null || windows <= 0) {
            return null;
        }
        long days = ChronoUnit.DAYS.between(q.getStartDate(), q.getEndDate()) + 1;
        MetricQuery p = new MetricQuery();
        p.setCategoryId(q.getCategoryId());
        p.setBrandId(q.getBrandId());
        p.setProductId(q.getProductId());
        p.setSku(q.getSku());
        p.setChannelId(q.getChannelId());
        p.setPeriod(q.getPeriod());
        p.setPeriods(q.getPeriods());
        p.setSentiment(q.getSentiment());
        p.setKeyword(q.getKeyword());
        p.setTagId(q.getTagId());
        p.setStartDate(q.getStartDate().minusDays(days * windows));
        p.setEndDate(q.getStartDate().minusDays(1));
        return p;
    }
}
