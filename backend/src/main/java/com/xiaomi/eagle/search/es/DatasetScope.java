package com.xiaomi.eagle.search.es;

import lombok.extern.slf4j.Slf4j;

import java.util.regex.Pattern;

/**
 * 数据集范围的唯一解析入口。
 *
 * <p>看板、评论列表、AI 查询、日报与预警都必须落到同一个 {@code datasetKey}，否则
 * 「看板 180 条、问答 181 条」这种跨数据集混算会直接体现在演示数字上。
 *
 * <p>规则：
 * <ol>
 *   <li>请求带了合法标识 → 用它（形如 {@code ds:美妆:demo} / {@code ds:口红:user}）；</li>
 *   <li>没带或格式不对 → 用配置的演示数据集（{@code eagle.search.es.default-dataset-key}）；</li>
 *   <li>永远返回非空，保证 ES 查询一定带 datasetKey 过滤。</li>
 * </ol>
 */
@Slf4j
public final class DatasetScope {

    /**
     * 合法尾部：demo / user / official。
     *
     * <p>official 是正式数据集的写法（L6 指标、官方采集通道、报告都用它）。这里必须认，
     * 否则请求 {@code ds:美妆:official} 会被静默换成演示数据集，页面标着「官方」却展示演示数据。
     */
    private static final Pattern LEGAL = Pattern.compile("^ds:[\\p{IsHan}a-z0-9._-]{1,40}:(demo|user|official)$");

    /** 严格解析：请求带了 key 但格式不认识时返回 null，由调用方拒绝，而不是悄悄换数据集。 */
    public static String rejectUnknown(String requested) {
        if (requested == null || requested.isBlank()) {
            return null;
        }
        String clean = requested.trim();
        return LEGAL.matcher(clean).matches() ? clean : "";
    }

    /** 启动时由 EsReviewSearchPort 用配置值注入，供没有配置对象的调用方（如问答响应）读。 */
    private static volatile String configured = "ds:美妆:demo";

    private DatasetScope() {
    }

    public static void configure(String key) {
        if (key != null && !key.isBlank()) {
            configured = key.trim();
        }
    }

    public static String configured() {
        return configured;
    }

    public static String resolve(String requested, String fallback) {
        if (requested != null && !requested.isBlank()) {
            String clean = requested.trim();
            if (LEGAL.matcher(clean).matches()) {
                return clean;
            }
            log.warn("非法 datasetKey={}，改用默认数据集 {}", clean, fallback);
        }
        return fallback;
    }
}
