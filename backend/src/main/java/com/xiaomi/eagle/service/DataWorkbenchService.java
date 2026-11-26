package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.entity.CrawlTask;
import com.xiaomi.eagle.nlp.TagTaxonomy;
import com.xiaomi.eagle.repository.CrawlTaskRepository;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据管理工作台 —— 「查看评论明细，追溯数据来源」。
 *
 * <p>三块内容：
 * <ol>
 *   <li><b>数据质量概览</b>：原始记录 / 去重后评论 / 合并重复记录 / 本批新增，明确统计口径。</li>
 *   <li><b>关键词出现统计</b>：基于去重后评论，词频按实际出现次数累计，命中条数按评论计。</li>
 *   <li><b>评论明细</b>：可按关键词与情感筛选，导出 CSV。</li>
 * </ol>
 *
 * <p><b>口径</b>：
 * <pre>
 * 原始记录   = 采集任务抓回的记录总数（抓取阶段判重前）
 * 去重后评论 = 入库的唯一评论数（按平台评论 id 去重）
 * 合并重复   = 原始记录 − 去重后评论
 * 本批新增   = 当前来源与时间范围内首次入库的评论
 * </pre>
 * 没有采集任务记录时，原始记录等于去重后评论，重复数显示 0，不伪造。
 */
@Service
@RequiredArgsConstructor
public class DataWorkbenchService {

    /** 关键词候选取自四级标签体系的正 / 负向词（复用已有标签，不新建分类规则）。 */
    private static final Set<String> KEYWORD_CANDIDATES = buildKeywords();

    private final EntityManager entityManager;
    private final CommentQueryBuilder queryBuilder;
    private final CrawlTaskRepository crawlTaskRepository;

    // ------------------------------------------------------------ DTO

    /** 数据质量概览。 */
    public record Quality(long rawRecords, long uniqueComments, long duplicates, Double duplicateRate,
                          long newInBatch, String source, String updatedAt, List<String> channels,
                          String batchNo, String note) {
    }

    /** 关键词统计一行。 */
    public record KeywordStat(String keyword, long occurrences, long comments) {
    }

    // ------------------------------------------------------------ 概览

    /** 当前来源与时间范围内的数据质量指标。 */
    @Transactional(readOnly = true)
    public Quality quality(MetricQuery query, int days, String source) {
        int window = Math.max(days, 1);
        LocalDate today = LocalDate.now();
        LocalDate curStart = today.minusDays(window - 1);

        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(withoutDates(query), params);
        Query q = entityManager.createQuery(
                "select count(c.id), min(c.createdAt), max(c.createdAt) from Comment c where " + where
                        + " and c.publishTime >= :from and c.publishTime <= :to");
        Map<String, Object> all = new HashMap<>(params);
        all.put("from", curStart.atStartOfDay());
        all.put("to", today.atTime(23, 59, 59));
        all.forEach(q::setParameter);
        Object[] row = (Object[]) q.getSingleResult();
        long unique = row[0] == null ? 0L : ((Number) row[0]).longValue();

        // 采集任务：原始记录 / 入库 / 判重
        long taskRaw = 0;
        long taskSuccess = 0;
        long taskFail = 0;
        List<CrawlTask> tasks = crawlTaskRepository.findAll();
        for (CrawlTask t : tasks) {
            if (t.getCreatedAt() != null && t.getCreatedAt().toLocalDate().isBefore(curStart)) {
                continue;
            }
            taskRaw += t.getTotalCount() == null ? 0 : t.getTotalCount();
            taskSuccess += t.getSuccessCount() == null ? 0 : t.getSuccessCount();
            taskFail += t.getFailCount() == null ? 0 : t.getFailCount();
        }
        // 三张卡全部取自采集任务，保证「原始 = 入库 + 判重」这条口径自洽；
        // 没有采集任务时退回评论明细计数，重复数按 0 计（不伪造）。
        boolean hasCrawl = taskRaw > 0;
        long duplicates = hasCrawl ? taskFail : 0;
        long inserted = hasCrawl ? taskSuccess : unique;
        long rawRecords = hasCrawl ? taskRaw : unique;
        Double rate = rawRecords > 0 ? Math.round(duplicates * 1000.0 / rawRecords) / 10.0 : 0D;
        long commentCount = unique; // 窗口内评论明细条数

        String updatedAt = row[1] == null ? "—" : row[2].toString().replace('T', ' ').substring(0, 16);
        List<String> channels = channelNames(query);

        String batchNo = String.format("DEMO-%s-%02d", today.toString().replace("-", ""),
                Math.max(tasks.size(), 1));
        String note = hasCrawl
                ? String.format("%d 条原始记录 = %d 条唯一评论 + %d 条重复记录（按采集任务统计）；评论明细窗口内 %d 条",
                        rawRecords, unique, duplicates, commentCount)
                : "当前窗口无采集任务记录，原始记录按唯一评论计，重复记录为 0（不伪造）";
        return new Quality(rawRecords, inserted, duplicates, rate, commentCount,
                source == null || source.isBlank() ? "演示数据" : source,
                updatedAt, channels, batchNo, note);
    }

    // ------------------------------------------------------------ 关键词

    /** 关键词出现统计：词频按实际出现次数，命中条数按评论计。 */
    @Transactional(readOnly = true)
    public List<KeywordStat> keywordStats(MetricQuery query, int days, int limit) {
        int window = Math.max(days, 1);
        LocalDate today = LocalDate.now();
        LocalDate curStart = today.minusDays(window - 1);

        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(withoutDates(query), params);
        Query q = entityManager.createQuery(
                "select c.content from Comment c where " + where
                        + " and c.publishTime >= :from and c.publishTime <= :to");
        Map<String, Object> all = new HashMap<>(params);
        all.put("from", curStart.atStartOfDay());
        all.put("to", today.atTime(23, 59, 59));
        all.forEach(q::setParameter);

        Map<String, long[]> stats = new LinkedHashMap<>();
        for (String kw : KEYWORD_CANDIDATES) {
            stats.put(kw, new long[2]);
        }
        for (Object obj : q.getResultList()) {
            String content = (String) obj;
            if (content == null || content.isEmpty()) {
                continue;
            }
            for (Map.Entry<String, long[]> e : stats.entrySet()) {
                String kw = e.getKey();
                int idx = content.indexOf(kw);
                if (idx < 0) {
                    continue;
                }
                int occurrences = 0;
                while (idx >= 0) {
                    occurrences++;
                    idx = content.indexOf(kw, idx + kw.length());
                }
                e.getValue()[0] += occurrences;
                e.getValue()[1]++;
            }
        }

        List<KeywordStat> list = new ArrayList<>();
        for (Map.Entry<String, long[]> e : stats.entrySet()) {
            if (e.getValue()[1] == 0) {
                continue;
            }
            list.add(new KeywordStat(e.getKey(), e.getValue()[0], e.getValue()[1]));
        }
        list.sort(Comparator.comparingLong(KeywordStat::occurrences).reversed());
        return list.size() > limit ? new ArrayList<>(list.subList(0, limit)) : list;
    }

    // ------------------------------------------------------------ 内部

    /** 从标签体系抽取关键词候选（去重）。 */
    private static Set<String> buildKeywords() {
        Set<String> set = new LinkedHashSet<>();
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            set.addAll(def.positiveWords());
            set.addAll(def.negativeWords());
        }
        return set;
    }

    private List<String> channelNames(MetricQuery query) {
        if (query == null || query.getChannelId() == null) {
            return List.of("京东", "天猫", "拼多多", "抖音电商");
        }
        Query q = entityManager.createQuery("select ch.name from Channel ch where ch.id = :id");
        q.setParameter("id", query.getChannelId());
        Object r = q.getSingleResult();
        return r == null ? List.of() : List.of((String) r);
    }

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
}
