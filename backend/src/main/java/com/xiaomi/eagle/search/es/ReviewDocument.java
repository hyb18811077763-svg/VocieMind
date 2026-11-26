package com.xiaomi.eagle.search.es;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 评论索引文档（ES 侧的唯一真相）。
 *
 * <p>字段命名与查询契约一一对应：ID / 数据集 / 商品 / 维度 / 发布时间用精确字段，
 * 正文用全文字段；标签用 nested，一条评论多标签时标签占比之和可以超过 100%。
 */
public record ReviewDocument(
        long commentId,
        String platformCommentId,
        String datasetKey,
        String batchNo,
        String industry,
        boolean simulated,
        String sku,
        Long productId,
        Long brandId,
        Long categoryId,
        Long channelId,
        String moduleName,
        String source,
        int sentiment,
        String sentimentLabel,
        Integer score,
        LocalDateTime publishTime,
        LocalDate bizDate,
        String content,
        boolean appended,
        boolean deleted,
        long docVersion,
        List<TagRef> tags) {

    /** 兼容旧调用：不带批次号（历史/测试文档），批次过滤时不会被命中。 */
    public ReviewDocument(long commentId, String platformCommentId, String datasetKey, String industry,
                          boolean simulated, String sku, Long productId, Long brandId, Long categoryId,
                          Long channelId, String moduleName, String source, int sentiment, String sentimentLabel,
                          Integer score, LocalDateTime publishTime, LocalDate bizDate, String content,
                          boolean appended, boolean deleted, long docVersion, List<TagRef> tags) {
        this(commentId, platformCommentId, datasetKey, null, industry, simulated, sku, productId, brandId,
                categoryId, channelId, moduleName, source, sentiment, sentimentLabel, score, publishTime,
                bizDate, content, appended, deleted, docVersion, tags);
    }

    /** 标签引用：带上层级与极性，便于按路径过滤、按极性算问题占比。 */
    public record TagRef(long tagId, String name, int level, String polarity, String path) {
    }

    public static ReviewDocument tombstone(long commentId, String datasetKey, long docVersion) {
        return new ReviewDocument(commentId, null, datasetKey, null, industryOf(datasetKey), isDemo(datasetKey),
                null, null, null, null, null, null, null, 0, "中评", null, null, null, null, false, true,
                docVersion, List.of());
    }

    public static String industryOf(String datasetKey) {
        if (datasetKey == null) {
            return null;
        }
        String[] parts = datasetKey.split(":");
        return parts.length >= 2 ? parts[1] : null;
    }

    public static boolean isDemo(String datasetKey) {
        return datasetKey != null && datasetKey.endsWith(":demo");
    }

    public Map<String, Object> toSource() {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("commentId", commentId);
        map.put("platformCommentId", platformCommentId);
        map.put("datasetKey", datasetKey);
        // 批次是精确匹配字段：导入页「查评论」靠它把范围收窄到某一批
        map.put("batchNo", batchNo);
        map.put("industry", industry);
        map.put("simulated", simulated);
        map.put("sku", sku);
        map.put("productId", productId);
        map.put("brandId", brandId);
        map.put("categoryId", categoryId);
        map.put("channelId", channelId);
        map.put("moduleName", moduleName);
        map.put("source", source);
        map.put("sentiment", sentiment);
        map.put("sentimentLabel", sentimentLabel);
        map.put("score", score);
        map.put("publishTime", publishTime == null ? null
                : publishTime.atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli());
        map.put("bizDate", bizDate == null ? null : bizDate.toString());
        map.put("content", content);
        map.put("appended", appended);
        map.put("deleted", deleted);
        map.put("docVersion", docVersion);
        map.put("tags", tags == null ? List.of() : tags.stream().map(t -> Map.of(
                "tagId", t.tagId(),
                "name", t.name() == null ? "" : t.name(),
                "level", t.level(),
                "polarity", t.polarity() == null ? "NONE" : t.polarity(),
                "path", t.path() == null ? "" : t.path())).toList());
        return map;
    }
}
