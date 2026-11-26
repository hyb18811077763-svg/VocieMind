package com.xiaomi.eagle.query;

import java.util.List;

/**
 * 证据查询条件：在同一 {@link QueryScope} 上追加标签/情感/关键词，不另开口径。
 *
 * <p>{@code metricId} 用来保证「指标 → 证据」的条件一致：
 * N/K 的证据必须都是负面（K 还要求有四级标签），否则点开「30 条差评」却看到好评，
 * 用户会先怀疑整套指标。
 */
public record EvidenceCriteria(String metricId, List<Long> tagIds, Integer sentiment,
                               String keyword, int page, int size) {

    public EvidenceCriteria {
        tagIds = tagIds == null ? List.of() : List.copyOf(tagIds);
    }

    public static EvidenceCriteria of(String metricId, List<Long> tagIds, Integer sentiment,
                                      String keyword, Integer page, Integer size) {
        return new EvidenceCriteria(metricId, tagIds, sentiment, keyword,
                page == null ? 1 : page, size == null ? 20 : size);
    }
}
