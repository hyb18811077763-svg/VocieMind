package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 评论查询条件构建器。
 *
 * <p>把 PRD 的筛选条（品类 / 品牌 / 机型 / 渠道 / 时间）翻译成统一的 JPQL where 片段，
 * 供统计（聚合）与检索（明细）复用同一套口径。
 */
@Component
@RequiredArgsConstructor
public class CommentQueryBuilder {

    private final CategoryRepository categoryRepository;
    private final TagRepository tagRepository;

    /** 构建 where 片段与参数。 */
    public String where(MetricQuery q, Map<String, Object> params) {
        List<String> conds = new ArrayList<>();
        if (q == null) {
            return "1=1";
        }
        if (q.getCategoryId() != null) {
            List<Long> ids = resolveCategoryIds(q.getCategoryId());
            if (!ids.isEmpty()) {
                params.put("catIds", ids);
                conds.add("c.categoryId in :catIds");
            }
        }
        if (q.getBrandId() != null) {
            params.put("brandId", q.getBrandId());
            conds.add("c.brandId = :brandId");
        }
        if (q.getProductId() != null) {
            params.put("productId", q.getProductId());
            conds.add("c.productId = :productId");
        }
        if (StringUtils.hasText(q.getSku())) {
            params.put("sku", q.getSku().trim());
            conds.add("c.sku = :sku");
        }
        if (q.getChannelId() != null) {
            params.put("channelId", q.getChannelId());
            conds.add("c.channelId = :channelId");
        }
        if (q.getStartDate() != null) {
            params.put("start", q.getStartDate().atStartOfDay());
            conds.add("c.publishTime >= :start");
        }
        if (q.getEndDate() != null) {
            params.put("end", q.getEndDate().plusDays(1).atStartOfDay());
            conds.add("c.publishTime < :end");
        }
        // 数据集必须落到 SQL：关系库没有 datasetKey 列，只能按「导入批次归属」圈定，
        // 没有批次的种子数据属于演示数据集。缺这一条，ES 关掉时问答/看板会把别的数据集算进来。
        if (StringUtils.hasText(q.getDatasetKey())) {
            String ds = q.getDatasetKey().trim();
            String legacy = com.xiaomi.eagle.search.es.DatasetKeys.legacyOf(ds);
            params.put("dsKey", ds);
            params.put("legacyKey", legacy);
            String inOwn = "c.batchNo in (select b.batchNo from ReviewImportBatch b "
                    + "where b.datasetKey = :dsKey or b.datasetKey = :legacyKey)";
            // 演示数据集的种子评论没有批次号，必须一起算进来；其它数据集只认自己的批次
            boolean demoDataset = "beauty-demo".equals(legacy);
            conds.add(demoDataset ? "(c.batchNo is null or " + inOwn + ")" : inOwn);
        }
        if (q.getSentiment() != null) {
            params.put("sentiment", q.getSentiment());
            conds.add("c.sentiment = :sentiment");
        }
        if (StringUtils.hasText(q.getKeyword())) {
            params.put("keyword", like(q.getKeyword()));
            conds.add("c.content like :keyword escape '!' ");
        }
        if (q.getTagId() != null) {
            List<Long> tagIds = resolveTagIds(q.getTagId());
            if (!tagIds.isEmpty()) {
                params.put("tagIds", tagIds);
                conds.add("exists (select 1 from CommentTag ct where ct.commentId = c.id and ct.tagId in :tagIds)");
            }
        }
        return conds.isEmpty() ? "1=1" : String.join(" and ", conds);
    }

    /** 品类下钻：包含所有子孙品类。 */
    public List<Long> resolveCategoryIds(Long categoryId) {
        Set<Long> result = new HashSet<>();
        result.add(categoryId);
        List<Category> all = categoryRepository.findAll();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Category c : all) {
                if (c.getParentId() != null && result.contains(c.getParentId()) && result.add(c.getId())) {
                    changed = true;
                }
            }
        }
        return new ArrayList<>(result);
    }

    public Long rootCategory(Long id){
        if(id==null)return null;
        Set<Long> seen=new HashSet<>();Long current=id;
        while(seen.add(current)){var c=categoryRepository.findById(current);if(c.isEmpty()||c.get().getParentId()==null)return current;current=c.get().getParentId();}
        return id;
    }

    /** 转义 LIKE 通配符，避免把用户输入当模式。 */
    public String like(String keyword) {
        String raw = keyword.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + raw + "%";
    }

    /** 标签下钻：包含所有子孙标签。 */
    public List<Long> resolveTagIds(Long tagId) {
        Set<Long> result = new HashSet<>();
        result.add(tagId);
        List<Tag> all = tagRepository.findAll();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Tag t : all) {
                if (t.getParentId() != null && result.contains(t.getParentId()) && result.add(t.getId())) {
                    changed = true;
                }
            }
        }
        return new ArrayList<>(result);
    }

    /** 空参数容器。 */
    public Map<String, Object> newParams() {
        return new HashMap<>();
    }
}
