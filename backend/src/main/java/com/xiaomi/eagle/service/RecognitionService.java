package com.xiaomi.eagle.service;

import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.mq.ResultMessage;
import com.xiaomi.eagle.mq.ResultQueue;
import com.xiaomi.eagle.nlp.SentimentAnalyzer;
import com.xiaomi.eagle.nlp.SkuNormalizer;
import com.xiaomi.eagle.nlp.TagExtractor;
import com.xiaomi.eagle.nlp.TagTaxonomy;
import com.xiaomi.eagle.repository.BrandRepository;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 识别服务 —— 对应「茉莉（离线识别）+ 韭葱（自然语言预测）」。
 *
 * <p>链路：原始评论 → 按平台评论 id 去重 → 归一标准机型 → 整句情感 → 四级标签 → 落库 → 投递消息队列。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecognitionService {

    private final CommentRepository commentRepository;
    private final CommentTagRepository commentTagRepository;
    private final TagRepository tagRepository;
    private final ProductRepository productRepository;
    private final BrandRepository brandRepository;
    private final CategoryRepository categoryRepository;
    private final ChannelRepository channelRepository;
    private final SentimentAnalyzer sentimentAnalyzer;
    private final TagExtractor tagExtractor;
    private final SkuNormalizer skuNormalizer;
    private final ResultQueue resultQueue;
    private final RawArchiveService rawArchive;
    private final ReviewSyncService reviewSync;
    private final com.xiaomi.eagle.repository.ReviewImportBatchRepository importBatchRepository;

    /** 识别结果。 */
    public record RecognitionOutput(int total, int inserted, int duplicated, int invalid, int cleanFailed, List<String> failures) {
    }

    /** 批量识别并入库。 */
    @Transactional
    public RecognitionOutput recognize(Product product, List<RawComment> raws) {
        return recognizeBatch(product,raws,null);
    }

    @Transactional
    public RecognitionOutput recognizeBatch(Product product, List<RawComment> raws, String batchNo) {
        List<com.xiaomi.eagle.entity.RawCapture> archive = batchNo==null ? List.of() : rawArchive.capture(product.getId(),raws,batchNo);
        if(!archive.isEmpty()) org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){
            @Override public void afterCompletion(int status){rawArchive.finish(archive,status==STATUS_COMMITTED);}
        });
        List<com.xiaomi.eagle.entity.RawCapture> storedArchive = new ArrayList<>();
        Set<String> existing = new HashSet<>(commentRepository.findAllPlatformCommentIds());
        List<Comment> toSave = new ArrayList<>();
        List<List<Long>> tagIdsPerComment = new ArrayList<>();
        List<List<String>> pathsPerComment = new ArrayList<>();
        int duplicated = 0, invalid = 0, cleanFailed = 0;
        List<String> failures = new ArrayList<>();

        Brand brand = product.getBrandId() == null ? null
                : brandRepository.findById(product.getBrandId()).orElse(null);
        Category category = product.getCategoryId() == null ? null
                : categoryRepository.findById(product.getCategoryId()).orElse(null);
        Channel channel = product.getChannelId() == null ? null
                : channelRepository.findById(product.getChannelId()).orElse(null);

        // 商品主数据里已配置标准机型时直接用它；只有从原始标题反推时才走归一化，
        // 否则「ZARA 亚麻衬衫」这类带空格的标题会被裁成「ZARA」，与筛选器选项对不上。
        String sku = (product.getSku() != null && !product.getSku().isBlank())
                ? product.getSku()
                : skuNormalizer.normalize(product.getTitle());
        Map<String, Long> tagIdCache = new LinkedHashMap<>();

        for (int rawIndex=0;rawIndex<raws.size();rawIndex++) {
            RawComment raw=raws.get(rawIndex);
            com.xiaomi.eagle.entity.RawCapture captured=archive.isEmpty()?null:archive.get(rawIndex);
            if (raw==null || raw.platformCommentId()==null || raw.platformCommentId().isBlank() || raw.content()==null || raw.content().isBlank() || raw.publishTime()==null || (raw.score()!=null && (raw.score()<1 || raw.score()>5))) {
                if(captured!=null){captured.setStatus("INVALID");captured.setReason("缺少来源ID、正文、发表时间，或评分超出1~5");}
                invalid++; failures.add("校验不通过："+(raw==null?"空记录":raw.platformCommentId())); continue;
            }
            if (!existing.add(raw.platformCommentId())) {
                if(captured!=null){captured.setStatus("DUPLICATE");captured.setDuplicateSourceId(raw.platformCommentId());captured.setReason("来源记录ID已存在，保留本次原文，不重复参与分析");}
                duplicated++;
                continue;
            }
            String cleaned = raw.content().strip().replaceAll("[\\t\\r\\n ]+", " ");
            if(cleaned.isBlank() || cleaned.length()>4000){if(captured!=null){captured.setStatus("CLEAN_FAILED");captured.setReason("清洗后为空或超过4000字");}cleanFailed++;failures.add("清洗失败（空文本或超长）："+raw.platformCommentId());continue;}
            // 外部数据集自带情感标注时优先使用，否则交给整句情感分析模型
            String external = raw.sentiment();
            String label = external != null ? external : sentimentAnalyzer.analyze(raw.content()).getLabel();

            Comment c = new Comment();
            c.setPlatformCommentId(raw.platformCommentId());
            c.setContent(cleaned);
            c.setCleanedAt(java.time.LocalDateTime.now()); c.setBatchNo(batchNo); c.setCleaningVersion("whitespace-v1");
            c.setScore(raw.score());
            c.setSentiment("好评".equals(label) ? 1 : ("差评".equals(label) ? -1 : 0));
            c.setSentimentLabel(label);
            c.setSku(sku);
            c.setProductId(product.getId());
            c.setBrandId(product.getBrandId());
            c.setCategoryId(product.getCategoryId());
            c.setChannelId(product.getChannelId());
            c.setAppended(raw.appended() != null && raw.appended());
            c.setSource(channel == null ? null : channel.getName());
            c.setPublishTime(raw.publishTime());
            c.setEngine(external != null ? "dataset-label" : "rule-v1");
            toSave.add(c);
            if(captured!=null){captured.setStatus("STORED");captured.setCleanedContent(cleaned);captured.setCleanedAt(c.getCleanedAt());captured.setCleaningVersion("whitespace-v1");storedArchive.add(captured);}

            // 标签：三级命中 → 向上补齐 L1/L2 → 生成四级
            List<Long> tagIds = new ArrayList<>();
            List<String> paths = new ArrayList<>();
            for (TagExtractor.Hit hit : tagExtractor.extract(raw.content())) {
                TagTaxonomy.L3Def def = hit.def();
                Long l1Id = ensureTag(def.l1(), 1, null, null, tagIdCache);
                Long l2Id = ensureTag(def.l2(), 2, l1Id, null, tagIdCache);
                Long l3Id = ensureTag(def.l3(), 3, l2Id, null, tagIdCache);
                String l4Name = def.l3() + (hit.positive() ? "正向评价" : "负向评价");
                Long l4Id = ensureTag(l4Name, 4, l3Id, hit.positive() ? "POSITIVE" : "NEGATIVE", tagIdCache);
                tagIds.add(l1Id);
                tagIds.add(l2Id);
                tagIds.add(l3Id);
                tagIds.add(l4Id);
                paths.add(def.l1() + " / " + def.l2() + " / " + def.l3() + " / " + l4Name);
                if (c.getModuleName() == null) {
                    c.setModuleName(def.l1());
                }
            }
            tagIdsPerComment.add(tagIds);
            pathsPerComment.add(paths);
        }

        List<Comment> saved = commentRepository.saveAll(toSave);
        List<CommentTag> links = new ArrayList<>();
        List<ResultMessage> messages = new ArrayList<>();
        for (int i = 0; i < saved.size(); i++) {
            Comment c = saved.get(i);
            if(!storedArchive.isEmpty())storedArchive.get(i).setCommentId(c.getId());
            // 同一条评论可能命中同一 L1/L2 下的多个三级对象，去重后再建关联
            for (Long tid : new LinkedHashSet<>(tagIdsPerComment.get(i))) {
                links.add(new CommentTag(c.getId(), tid));
            }
            messages.add(new ResultMessage(
                    c.getId(),
                    c.getPlatformCommentId(),
                    c.getContent(),
                    c.getSku(),
                    product.getTitle(),
                    brand == null ? null : brand.getName(),
                    category == null ? null : category.getName(),
                    channel == null ? null : channel.getName(),
                    c.getSentiment(),
                    c.getSentimentLabel(),
                    c.getPublishTime(),
                    String.join(" | ", pathsPerComment.get(i))));
        }
        commentTagRepository.saveAll(links);
        // 同一事务里记索引事件：评论与标签落库成功才进入同步队列
        if (reviewSync.enabled()) {
            String datasetKey = batchNo == null ? null
                    : importBatchRepository.findByBatchNo(batchNo).map(b -> b.getDatasetKey()).orElse(null);
            reviewSync.record(saved, datasetKey);
        }
        int n = resultQueue.submitAll(messages);
        log.info("识别完成: 新增 {} 条, 去重 {} 条, 索引消息投递 {}/{} 条",
                saved.size(), duplicated, n, messages.size());
        return new RecognitionOutput(raws.size(), saved.size(), duplicated, invalid, cleanFailed, failures);
    }

    /** 查找或创建标签。 */
    private Long ensureTag(String name, int level, Long parentId, String polarity, Map<String, Long> cache) {
        String key = level + "|" + name;
        Long cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        Optional<Tag> existing = tagRepository.findFirstByNameAndLevel(name, level);
        Tag tag;
        if (existing.isPresent()) {
            tag = existing.get();
            if (tag.getParentId() == null && parentId != null) {
                tag.setParentId(parentId);
                tagRepository.save(tag);
            }
        } else {
            tag = new Tag(name, level, parentId, polarity);
            tag = tagRepository.save(tag);
        }
        cache.put(key, tag.getId());
        return tag.getId();
    }
}
