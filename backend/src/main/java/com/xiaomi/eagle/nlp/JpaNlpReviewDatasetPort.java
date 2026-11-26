package com.xiaomi.eagle.nlp;

import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import com.xiaomi.eagle.search.es.DatasetKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 数据集归属的关系库实现：评论 → 导入批次 → 数据集。
 *
 * <p>规则照抄看板 / 问答那条（{@code CommentService#spec} 的 datasetKey 分支），
 * 只认两代写法：{@code ds:<名称>:<user|demo|official>} 与新/旧批次名 {@code beauty-demo}；
 * <b>没有批次的种子评论只属于演示数据集</b> —— 与「seed 数据归 demo」的既有口径一致。
 */
@Slf4j
@Service
public class JpaNlpReviewDatasetPort implements NlpReviewDatasetPort {

    /** 历史批次名：{@code ds:美妆:demo} 在这一代写法里叫 beauty-demo。 */
    static final String DEMO_LEGACY = "beauty-demo";

    /**
     * 入库时给源站评论 ID 加过的通道前缀（{@code off:http:demo-7002-1}）。
     *
     * <p>NLP 任务里存的是<b>源站 ID</b>（{@code demo-7002-1}），评论表里存的是<b>带通道前缀的 ID</b>，
     * 两代写法并存且前缀不在代码里（历史采集器直接写库），所以这里做配置化：先按原样查，
     * 再按这些前缀补查一遍。前缀写错只会少归属（列表少一行），不会把数据算到别的数据集。
     */
    @Value("${eagle.nlp.review-doc.link-prefixes:off:http:,nlp:HTTP:,nlp:test:}")
    private String linkPrefixes = "off:http:,nlp:HTTP:,nlp:test:";

    private final CommentRepository commentRepository;
    private final ReviewImportBatchRepository batchRepository;

    public JpaNlpReviewDatasetPort(CommentRepository commentRepository,
                                   ReviewImportBatchRepository batchRepository) {
        this.commentRepository = commentRepository;
        this.batchRepository = batchRepository;
    }

    @Override
    public Map<String, String> inDataset(String datasetKey, Collection<String> commentIds) {
        Map<String, String> out = new LinkedHashMap<>();
        if (datasetKey == null || datasetKey.isBlank() || commentIds == null || commentIds.isEmpty()) {
            return out;
        }
        List<String> ids = commentIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return out;
        }
        String dataset = datasetKey.trim();
        String legacy = DatasetKeys.legacyOf(dataset);
        boolean demo = DEMO_LEGACY.equals(legacy);
        List<String> batches = batchRepository.findBatchNosByDatasetKey(dataset, legacy);
        List<String> prefixes = prefixes();
        List<String> lookups = new ArrayList<>(ids);
        for (String prefix : prefixes) {
            for (String id : ids) {
                lookups.add(prefix + id);
            }
        }
        for (Object[] row : commentRepository.findScopeRows(lookups)) {
            String rawId = row[0] == null ? null : String.valueOf(row[0]);
            if (rawId == null) {
                continue;
            }
            String commentId = stripPrefix(rawId, prefixes);
            String platform = row[1] == null ? null : String.valueOf(row[1]);
            String batchNo = row[2] == null ? null : String.valueOf(row[2]);
            if (batchNo == null || batchNo.isBlank()) {
                // 种子数据没有批次：只属于演示数据集，不能出现在 user / official 的列表里
                if (demo) {
                    out.put(commentId, platform);
                }
                continue;
            }
            if (batches.contains(batchNo)) {
                out.put(commentId, platform);
                continue;
            }
            // 没有对应的导入批次行（官方通道写的 OFFICIAL-* / 直接入仓的 NLP-*）也要能归属：
            // 只按批次前缀判定，不让「批次表缺行」把正式数据算成演示数据，也不反过来把演示算成正式。
            String tail = dataset.substring(dataset.lastIndexOf(':') + 1);
            String upper = batchNo.trim().toUpperCase(Locale.ROOT);
            if (upper.startsWith("OFFICIAL") && "official".equalsIgnoreCase(tail)) {
                out.put(commentId, platform);
            } else if (!upper.startsWith("OFFICIAL") && demo) {
                out.put(commentId, platform);
            }
        }
        return out;
    }

    private List<String> prefixes() {
        if (linkPrefixes == null || linkPrefixes.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : linkPrefixes.split(",")) {
            String p = part == null ? "" : part.trim();
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    /** {@code off:http:demo-7002-1} → {@code demo-7002-1}；不带前缀的原样返回。 */
    static String stripPrefix(String platformCommentId, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (platformCommentId.startsWith(prefix) && platformCommentId.length() > prefix.length()) {
                return platformCommentId.substring(prefix.length());
            }
        }
        return platformCommentId;
    }

    @Override
    public String batchDatasetOf(String platformCommentId) {
        if (platformCommentId == null || platformCommentId.isBlank()) {
            return null;
        }
        List<String> batchNos = commentRepository.findBatchNosByPlatformCommentId(platformCommentId.trim());
        for (String batchNo : batchNos) {
            if (batchNo == null || batchNo.isBlank()) {
                continue;
            }
            return batchRepository.findByBatchNo(batchNo)
                    .map(batch -> batch.getDatasetKey())
                    .orElse(null);
        }
        return null;
    }

    /** 历史批次名 ↔ 数据集键的归一：{@code beauty-demo | user | ds:...} → {@code ds:<industry>:<tail>}。 */
    static String normalizeDataset(String raw, String fallbackDataset) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (key.toLowerCase(Locale.ROOT).startsWith("ds:")) {
            return key;
        }
        String fallback = fallbackDataset == null ? "" : fallbackDataset.trim();
        if (!fallback.toLowerCase(Locale.ROOT).startsWith("ds:")) {
            return null;
        }
        int idx = fallback.lastIndexOf(':');
        if (idx <= 2) {
            return null;
        }
        String tail = DEMO_LEGACY.equals(key) ? "demo" : key;
        return fallback.substring(0, idx + 1) + tail;
    }
}
