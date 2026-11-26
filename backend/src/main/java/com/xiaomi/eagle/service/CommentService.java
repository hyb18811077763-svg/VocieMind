package com.xiaomi.eagle.service;

import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentIndex;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.CommentIndexRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import lombok.RequiredArgsConstructor;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import jakarta.persistence.EntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 评论检索服务 —— 对应「鹰眼平台口碑搜索 + 评论明细下钻」。
 *
 * <p>检索走 idx_comment（对应搜索引擎文档），聚合与统计走 fact_comment（对应结果库）。
 */
@Service
@RequiredArgsConstructor
public class CommentService {

    private final CommentRepository commentRepository;
    private final CommentIndexRepository commentIndexRepository;
    private final CommentTagRepository commentTagRepository;
    private final ProductRepository productRepository;
    private final BrandRepository brandRepository;
    private final CategoryRepository categoryRepository;
    private final ChannelRepository channelRepository;
    private final TagRepository tagRepository;
    private final CommentQueryBuilder queryBuilder;
    private final EntityManager entityManager;
    private final org.springframework.beans.factory.ObjectProvider<EsReviewSearchPort> esPortProvider;

    private EsReviewSearchPort es() {
        return esPortProvider.getIfAvailable();
    }

    /** 当前调用来源是否已切到 ES（未开启/未连上都是 false，自动回落关系库）。 */
    private boolean esRead() {
        EsReviewSearchPort port = es();
        return port != null && port.active();
    }

    /** 评论明细分页（从结果库）。 */
    @Transactional(readOnly = true)
    public PageResult<ViewModels.CommentView> page(MetricQuery query, String keyword, int page, int size) {
        MetricQuery q = normalize(query, keyword);
        if (esRead()) {
            return es().page(q, q.getKeyword(), page, size);
        }
        Page<Comment> result = commentRepository.findAll(spec(q, q.getKeyword()),
                PageRequest.of(Math.max(page - 1, 0), Math.min(Math.max(size, 1), 200),
                        Sort.by(Sort.Direction.DESC, "publishTime")));
        return PageResult.of(result, this::toView);
    }

    /**
     * 口碑搜索：与看板统计、分析明细、CSV 使用同一套筛选构造器。
     */
    @Transactional(readOnly = true)
    public ViewModels.SearchResult search(String keyword, MetricQuery query, int page, int size) {
        MetricQuery q = normalize(query, keyword);
        if (esRead()) {
            ViewModels.SearchResult result = es().search(keyword, q, page, size);
            result.setHighlights(highlightSnippets(q.getKeyword(), result.getRecords().stream()
                    .map(ViewModels.CommentView::getContent).toList()));
            return result;
        }
        Specification<Comment> specification = spec(q, q.getKeyword());
        Page<Comment> result = commentRepository.findAll(specification,
                PageRequest.of(Math.max(page - 1, 0), Math.min(Math.max(size, 1), 200),
                        Sort.by(Sort.Direction.DESC, "publishTime")));
        Map<Integer, Long> sentimentCounts = countCommentSentiment(specification);
        long good = sentimentCounts.getOrDefault(1, 0L);
        long mid = sentimentCounts.getOrDefault(0, 0L);
        long bad = sentimentCounts.getOrDefault(-1, 0L);
        List<ViewModels.CommentView> views = result.getContent().stream().map(this::toView).toList();
        return ViewModels.SearchResult.builder()
                .total(result.getTotalElements())
                .goodCount(good)
                .midCount(mid)
                .badCount(bad)
                .psi(Metrics.psi(good, bad))
                .records(views)
                .highlights(highlightSnippets(q.getKeyword(), views.stream().map(ViewModels.CommentView::getContent).toList()))
                .build();
    }

    /** 导出 CSV（表格下载）。 */
    @Transactional(readOnly = true)
    public byte[] exportCsv(MetricQuery query, String keyword) {
        MetricQuery q = normalize(query, keyword);
        if (esRead()) {
            return csvOf(es().exportAll(q, q.getKeyword(), 50_000));
        }
        List<Comment> comments = commentRepository.findAll(spec(q, q.getKeyword()),
                Sort.by(Sort.Direction.DESC, "publishTime"));
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             CSVPrinter printer = new CSVPrinter(new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8),
                     CSVFormat.DEFAULT.withHeader("评论ID", "商品/SKU", "品牌", "品类", "渠道", "情感", "评分",
                             "追评", "发表时间", "评论内容"))) {
            // Excel 需要 BOM 才能正确识别 UTF-8 中文
            out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            Map<Long, String> brandNames = new LinkedHashMap<>();
            brandRepository.findAll().forEach(b -> brandNames.put(b.getId(), b.getName()));
            Map<Long, String> categoryNames = new LinkedHashMap<>();
            categoryRepository.findAll().forEach(c -> categoryNames.put(c.getId(), c.getName()));
            Map<Long, String> channelNames = new LinkedHashMap<>();
            channelRepository.findAll().forEach(c -> channelNames.put(c.getId(), c.getName()));
            for (Comment c : comments) {
                printer.printRecord(
                        c.getPlatformCommentId(),
                        c.getSku(),
                        brandNames.get(c.getBrandId()),
                        categoryNames.get(c.getCategoryId()),
                        channelNames.get(c.getChannelId()),
                        c.getSentimentLabel(),
                        c.getScore() == null ? "—" : c.getScore(),
                        Boolean.TRUE.equals(c.getAppended()) ? "是" : "否",
                        c.getPublishTime() == null ? "" : c.getPublishTime().toString().replace('T', ' '),
                        c.getContent());
            }
            printer.flush();
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 按情感聚合统计全部命中结果（好 / 中 / 差桶）。 */
    private Map<Integer, Long> countSentiment(Specification<CommentIndex> spec) {
        jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        jakarta.persistence.criteria.CriteriaQuery<jakarta.persistence.Tuple> cq = cb.createTupleQuery();
        jakarta.persistence.criteria.Root<CommentIndex> root = cq.from(CommentIndex.class);
        cq.select(cb.tuple(root.get("sentiment"), cb.count(root)));
        cq.where(spec.toPredicate(root, cq, cb));
        cq.groupBy(root.get("sentiment"));
        Map<Integer, Long> map = new LinkedHashMap<>();
        for (jakarta.persistence.Tuple t : entityManager.createQuery(cq).getResultList()) {
            map.put(((Number) t.get(0)).intValue(), ((Number) t.get(1)).longValue());
        }
        return map;
    }

    /** 结果库查询条件。 */
    private Specification<Comment> spec(MetricQuery query, String keyword) {
        return (root, cq, cb) -> {
            List<jakarta.persistence.criteria.Predicate> ps = new ArrayList<>();
            if (query != null) {
                if(query.getSentiment()!=null) ps.add(cb.equal(root.get("sentiment"),query.getSentiment()));
                if (query.getCategoryId() != null) {
                    List<Long> ids = queryBuilder.resolveCategoryIds(query.getCategoryId());
                    ps.add(root.get("categoryId").in(ids));
                }
                if (query.getBrandId() != null) {
                    ps.add(cb.equal(root.get("brandId"), query.getBrandId()));
                }
                if (query.getProductId() != null) {
                    ps.add(cb.equal(root.get("productId"), query.getProductId()));
                }
                if (query.getSku() != null && !query.getSku().isBlank()) {
                    ps.add(cb.equal(root.get("sku"), query.getSku().trim()));
                }
                if (query.getChannelId() != null) {
                    ps.add(cb.equal(root.get("channelId"), query.getChannelId()));
                }
                // 关系库这一列叫 source（评论来源串），与看板平台维度同源；空串不当作筛选
                if (query.getPlatform() != null && !query.getPlatform().isBlank()) {
                    List<String> plats = java.util.Arrays.stream(query.getPlatform().split(","))
                            .map(String::trim).filter(s -> !s.isEmpty()).toList();
                    if (plats.size() == 1) {
                        ps.add(cb.equal(root.get("source"), plats.get(0)));
                    } else if (!plats.isEmpty()) {
                        ps.add(root.get("source").in(plats));
                    }
                }
                if (query.getBatchNo() != null && !query.getBatchNo().isBlank()) {
                    ps.add(cb.equal(root.get("batchNo"), query.getBatchNo().trim()));
                }
                // 关系库没有 datasetKey 列：按导入批次归属圈定，种子评论（无批次）归演示数据集。
                // ES 关闭时这条是问答/看板/导出不串数据集的唯一保障。
                if (query.getDatasetKey() != null && !query.getDatasetKey().isBlank()) {
                    String ds = query.getDatasetKey().trim();
                    String legacy = com.xiaomi.eagle.search.es.DatasetKeys.legacyOf(ds);
                    List<String> ownBatches = entityManager.createQuery(
                                    "select b.batchNo from ReviewImportBatch b "
                                            + "where b.datasetKey = :ds or b.datasetKey = :legacy", String.class)
                            .setParameter("ds", ds).setParameter("legacy", legacy).getResultList();
                    jakarta.persistence.criteria.Predicate own = ownBatches.isEmpty()
                            ? cb.disjunction()
                            : root.get("batchNo").in(ownBatches);
                    ps.add("beauty-demo".equals(legacy)
                            ? cb.or(cb.isNull(root.get("batchNo")), own) : own);
                }
                if (query.getStartDate() != null) {
                    ps.add(cb.greaterThanOrEqualTo(root.get("publishTime"), query.getStartDate().atStartOfDay()));
                }
                if (query.getEndDate() != null) {
                    ps.add(cb.lessThan(root.get("publishTime"), query.getEndDate().plusDays(1).atStartOfDay()));
                }
            }
            String kw = keyword;
            if (kw == null && query != null) {
                kw = query.getKeyword();
            }
            if (kw != null && !kw.isBlank()) {
                ps.add(cb.like(root.get("content"), criteriaLike(kw), '!'));
            }
            if (query != null && query.getTagId() != null) {
                jakarta.persistence.criteria.Subquery<Long> sub = cq.subquery(Long.class);
                jakarta.persistence.criteria.Root<CommentTag> ct = sub.from(CommentTag.class);
                sub.select(ct.get("commentId"));
                sub.where(cb.equal(ct.get("commentId"), root.get("id")),
                        ct.get("tagId").in(queryBuilder.resolveTagIds(query.getTagId())));
                ps.add(cb.exists(sub));
            }
            return ps.isEmpty() ? cb.conjunction() : cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    /** 评论 → 视图（补齐名称与标签）。 */
    /** ES 模式的详情：ID 命中索引即可返回，不再回表。 */
    public java.util.Optional<ViewModels.CommentView> detail(long commentId) {
        if (esRead()) {
            return es().detail(commentId);
        }
        return commentRepository.findById(commentId).map(this::toView);
    }

    /** 导出 CSV（ES 模式）：表头与关系库完全一致，保证同一份筛选导出可比。 */
    private byte[] csvOf(List<ViewModels.CommentView> views) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             CSVPrinter printer = new CSVPrinter(new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8),
                     CSVFormat.DEFAULT.withHeader("评论ID", "商品/SKU", "品牌", "品类", "渠道", "情感", "评分",
                             "追评", "发表时间", "评论内容"))) {
            out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            for (ViewModels.CommentView v : views) {
                printer.printRecord(
                        v.getPlatformCommentId(),
                        v.getSku(),
                        v.getBrandName(),
                        v.getCategoryName(),
                        v.getChannelName(),
                        v.getSentimentLabel(),
                        v.getScore(),
                        Boolean.TRUE.equals(v.getAppended()) ? "是" : "否",
                        v.getPublishTime(),
                        v.getContent());
            }
            printer.flush();
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public ViewModels.CommentView toView(Comment c) {
        List<String> tags = new ArrayList<>();
        for (CommentTag ct : commentTagRepository.findByCommentId(c.getId())) {
            tagRepository.findById(ct.getTagId()).ifPresent(t -> tags.add(t.getName()));
        }
        return ViewModels.CommentView.builder()
                .id(c.getId())
                .platformCommentId(c.getPlatformCommentId())
                .content(c.getContent())
                .score(c.getScore())
                .sentiment(c.getSentiment())
                .sentimentLabel(c.getSentimentLabel())
                .sku(c.getSku())
                .productTitle(c.getProductId() == null ? null
                        : productRepository.findById(c.getProductId()).map(Product::getTitle).orElse(null))
                .brandName(c.getBrandId() == null ? null
                        : brandRepository.findById(c.getBrandId()).map(Brand::getName).orElse(null))
                .categoryName(c.getCategoryId() == null ? null
                        : categoryRepository.findById(c.getCategoryId()).map(Category::getName).orElse(null))
                .channelName(c.getChannelId() == null ? null
                        : channelRepository.findById(c.getChannelId()).map(Channel::getName).orElse(null))
                .appended(c.getAppended())
                .publishTime(c.getPublishTime())
                .tags(tags)
                .build();
    }

    private List<String> splitTags(String tagNames) {
        if (tagNames == null || tagNames.isBlank()) {
            return List.of();
        }
        return List.of(tagNames.split(" \\| "));
    }

    /** 搜索命中关键词高亮片段。 */
    private List<String> highlights(String keyword, List<CommentIndex> records) {
        List<String> list = new ArrayList<>();
        if (!StringUtils.hasText(keyword)) {
            return list;
        }
        String lower = keyword.toLowerCase(Locale.ROOT);
        for (CommentIndex idx : records) {
            String content = idx.getContent() == null ? "" : idx.getContent();
            int pos = content.toLowerCase(Locale.ROOT).indexOf(lower);
            if (pos >= 0) {
                int start = Math.max(0, pos - 20);
                int end = Math.min(content.length(), pos + keyword.length() + 30);
                list.add((start > 0 ? "..." : "") + content.substring(start, end)
                        + (end < content.length() ? "..." : ""));
            }
            if (list.size() >= 10) {
                break;
            }
        }
        return list;
    }

    public MetricQuery normalize(MetricQuery query, String keyword) {
        MetricQuery q = query == null ? new MetricQuery() : query;
        if (keyword != null && !keyword.isBlank()) {
            q.setKeyword(keyword);
        }
        return q;
    }

    private String criteriaLike(String keyword) {
        String raw = keyword.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + raw + "%";
    }

    private Map<Integer, Long> countCommentSentiment(Specification<Comment> spec) {
        jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        jakarta.persistence.criteria.CriteriaQuery<jakarta.persistence.Tuple> cq = cb.createTupleQuery();
        jakarta.persistence.criteria.Root<Comment> root = cq.from(Comment.class);
        cq.select(cb.tuple(root.get("sentiment"), cb.count(root)));
        cq.where(spec.toPredicate(root, cq, cb));
        cq.groupBy(root.get("sentiment"));
        Map<Integer, Long> map = new LinkedHashMap<>();
        for (jakarta.persistence.Tuple row : entityManager.createQuery(cq).getResultList()) {
            map.put(((Number) row.get(0)).intValue(), ((Number) row.get(1)).longValue());
        }
        return map;
    }

    private List<String> highlightSnippets(String keyword, List<String> contents) {
        if (!StringUtils.hasText(keyword) || contents == null) {
            return List.of();
        }
        String lower = keyword.toLowerCase(Locale.ROOT);
        List<String> list = new ArrayList<>();
        for (String content : contents) {
            if (content == null) {
                continue;
            }
            String hay = content.toLowerCase(Locale.ROOT);
            int pos = hay.indexOf(lower);
            if (pos >= 0) {
                int start = Math.max(0, pos - 20);
                int end = Math.min(content.length(), pos + keyword.length() + 30);
                list.add(content.substring(start, end));
            }
        }
        return list;
    }

}
