package com.xiaomi.eagle.query;

import java.util.List;

/**
 * 商品解析结果。
 *
 * <p>三态而不是「一个或 null」：歧义必须把真实候选带回去让调用方/人决定，
 * 内核绝不按前缀或相似度挑一个。
 *
 * <p>{@code historical=true} 表示商品已下架/历史：<b>仍然可查历史</b>，
 * status 不参与过滤，只做标注（下架不等于数据不存在，把历史数据藏起来才是错的）。
 */
public record ProductResolution(Status status, MatchKind matchedBy, List<SkuView> skus,
                                List<Candidate> candidates, String reason) {

    public enum Status {
        RESOLVED, AMBIGUOUS, NOT_FOUND
    }

    public enum MatchKind {
        SKU, ALIAS, SPU, SERIES, NONE
    }

    public ProductResolution {
        skus = skus == null ? List.of() : List.copyOf(skus);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    public static ProductResolution resolved(MatchKind kind, List<SkuView> skus, String reason) {
        return new ProductResolution(Status.RESOLVED, kind, skus, List.of(), reason);
    }

    public static ProductResolution ambiguous(String reason, List<Candidate> candidates) {
        return new ProductResolution(Status.AMBIGUOUS, MatchKind.NONE, List.of(), candidates, reason);
    }

    public static ProductResolution notFound(String reason, List<Candidate> candidates) {
        return new ProductResolution(Status.NOT_FOUND, MatchKind.NONE, List.of(), candidates, reason);
    }

    public boolean resolved() {
        return status == Status.RESOLVED && !skus.isEmpty();
    }

    public List<String> skuCodes() {
        return skus.stream().map(SkuView::sku).toList();
    }

    public record SkuView(String sku, String title, String status, boolean historical, Long productId) {
        public static SkuView of(String sku, String title, String status, Long productId) {
            boolean historical = status != null && !"在售".equals(status);
            return new SkuView(sku, title, status, historical, productId);
        }
    }

    /** 候选：sku + 为什么会被匹配到（让「歧义」可解释、可复现）。 */
    public record Candidate(String sku, String title, String status, String matchedBy, String reason) {
    }
}
