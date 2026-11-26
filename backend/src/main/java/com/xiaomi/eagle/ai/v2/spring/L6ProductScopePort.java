package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.query.ProductCatalogPort;
import com.xiaomi.eagle.query.ProductQuery;
import com.xiaomi.eagle.query.ProductResolution;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryRequest;
import com.xiaomi.eagle.query.QueryService;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * G2 的 L6 适配：授权、商品三态解析、QueryContext 冻结全部走既有 query 服务。
 *
 * <p>内核不拼任何 ES DSL：范围/权限/口径/预算/搜索视图只能由 L6 给出，
 * 这里只是把 L6 的 API 转成 V2 端口。
 *
 * <p>「从问题里识别商品」也复用 L6 的维表：候选词面来自 {@code dim_product}（sku / 外部 sku / 标题）、
 * {@code cfg_source_id_map} 的别名与已确认系列；命中后交给 {@link ProductService#resolve} 判三态，
 * 不在这里自己按字符串猜 sku。
 */
@Component
public class L6ProductScopePort implements AiProductScopePort {

    /** 短于这个长度的词面不做匹配（避免「美妆」这类行业词把每个问题都识别成商品）。 */
    private static final int MIN_SKU_LENGTH = 2;
    private static final int MIN_ALIAS_LENGTH = 3;
    private static final int MIN_TITLE_LENGTH = 4;

    private final ProductService products;
    private final QueryService queries;
    private final ProductCatalogPort catalog;

    public L6ProductScopePort(ProductService products, QueryService queries, ProductCatalogPort catalog) {
        this.products = products;
        this.queries = queries;
        this.catalog = catalog;
    }

    @Override
    public String authorize(String datasetKey) {
        return products.requireAuthorized(datasetKey);
    }

    @Override
    public Resolution resolveSku(String sku) {
        return toResolution(products.resolve(new ProductQuery(ProductQuery.Kind.SKU, sku)),
                ProductTarget.SKU, sku);
    }

    /**
     * 问题里出现的最长商品词面 → 交给 L6 解析。
     *
     * <p>为什么要「最长」：别名常常是系列名的前缀（「精华A」/「精华A升级版」），
     * 取最短会把「升级版」的提问解析成另一个商品，数字看着对、范围已经错了。
     */
    @Override
    public Optional<Resolution> resolveMentioned(String question) {
        String hit = longestMention(question);
        if (hit == null) {
            return Optional.empty();
        }
        return Optional.of(toResolution(products.resolve(ProductQuery.auto(hit)), null, hit));
    }

    @Override
    public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                              LocalDate startDate, LocalDate endDate) {
        return openContext(requestId, datasetKey, ProductTarget.ofSku(sku), startDate, endDate, List.of());
    }

    @Override
    public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                              LocalDate startDate, LocalDate endDate) {
        return openContext(requestId, datasetKey, target, startDate, endDate, List.of());
    }

    /**
     * 系列/SPU/别名保留原语义：L6 自己把词面展开成 sku 集合，避免「系列被压成单品」。
     *
     * <p>这里做两件容易出错、但必须只做一次的事：
     * <ul>
     *   <li><b>闭区间 → 左闭右开</b>：G2 的窗口是「含首尾的自然日」，{@link QueryRequest} 的 {@code to} 不含，
     *       直接透传会整整少查一天（真机表现为「问 11-24 单日，结果少了那天的 8 条」）；</li>
     *   <li><b>平台筛选进 QueryContext</b>：不传就等于「不限平台」，页面筛了平台也照旧全平台统计。</li>
     * </ul>
     */
    @Override
    public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                              LocalDate startDate, LocalDate endDate, List<String> platforms) {
        String value = target == null ? null : target.value();
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String kind = target.kind();
        LocalDate from = startDate;
        LocalDate toExclusive = endDate == null ? null : endDate.plusDays(1);
        QueryRequest request = new QueryRequest(datasetKey,
                ProductTarget.SKU.equals(kind) ? value : null,
                "SPU".equals(kind) ? value : null,
                "SERIES".equals(kind) ? value : null,
                "ALIAS".equals(kind) ? value : null,
                platforms == null ? List.<String>of() : platforms, from, toExclusive, null, null, "DAY",
                List.<String>of(), List.<Long>of(), null, false, null, null, requestId, null);
        return Optional.of(queries.open(request));
    }

    // ------------------------------------------------------------------ 内部

    private Resolution toResolution(ProductResolution resolution, String fallbackKind, String term) {
        String kind = kindOf(resolution, fallbackKind);
        if (resolution.resolved()) {
            return Resolution.found(kind, term, resolution.skuCodes(), resolution.reason());
        }
        List<String> candidates = resolution.candidates().stream()
                .map(ProductResolution.Candidate::sku).distinct().toList();
        if (candidates.isEmpty()) {
            candidates = resolution.skus().stream().map(ProductResolution.SkuView::sku).toList();
        }
        if (resolution.status() == ProductResolution.Status.AMBIGUOUS) {
            return Resolution.ambiguous(kind, term, candidates, resolution.reason());
        }
        return Resolution.missing(kind, term, candidates, resolution.reason());
    }

    private String kindOf(ProductResolution resolution, String fallbackKind) {
        ProductResolution.MatchKind matched = resolution.matchedBy();
        if (matched == null) {
            return fallbackKind == null ? ProductTarget.SKU : fallbackKind;
        }
        return switch (matched) {
            case SKU -> ProductTarget.SKU;
            case ALIAS -> "ALIAS";
            case SPU -> "SPU";
            case SERIES -> "SERIES";
            case NONE -> fallbackKind == null ? ProductTarget.SKU : fallbackKind;
        };
    }

    /** 维表词面里，在问题中出现的最长一个（忽略大小写，前后不做边界要求：中文没有空格分词）。 */
    private String longestMention(String question) {
        if (question == null || question.isBlank()) {
            return null;
        }
        String haystack = question.toLowerCase(Locale.ROOT);
        String best = null;
        for (String surface : lexicon()) {
            String needle = surface.toLowerCase(Locale.ROOT);
            if (haystack.contains(needle) && (best == null || needle.length() > best.length())) {
                best = surface;
            }
        }
        return best;
    }

    private Set<String> lexicon() {
        Set<String> surfaces = new LinkedHashSet<>();
        try {
            for (ProductCatalogPort.Row row : catalog.products()) {
                // sku/外部 sku 是强标识：短到 2 位也能认（「7002」就是一个 sku）
                addTerm(surfaces, row.sku(), MIN_SKU_LENGTH);
                addTerm(surfaces, row.externalSkuId(), MIN_SKU_LENGTH);
                // 标题是弱标识：太短会撞到行业词与通用词，要求整段或片段至少 4 个字符
                addTerm(surfaces, row.title(), MIN_TITLE_LENGTH);
            }
            for (ProductCatalogPort.AliasRow alias : catalog.aliases()) {
                addTerm(surfaces, alias.sourceId(), MIN_ALIAS_LENGTH);
            }
        } catch (RuntimeException e) {
            // 维表读不到时不要假装识别成功：退回「无商品范围」，由 G4 降级
            return Set.of();
        }
        for (String series : products.seriesNames()) {
            addTerm(surfaces, series, MIN_ALIAS_LENGTH);
        }
        return surfaces;
    }

    private void addTerm(Set<String> surfaces, String value, int minLength) {
        if (value == null) {
            return;
        }
        String term = value.trim();
        if (term.length() >= minLength) {
            surfaces.add(term);
        }
        // 标题里常带空格/符号，问题里不会原样出现：拆成可匹配的片段
        for (String piece : term.split("[\\s,，、/|()（）\\[\\]【】]+")) {
            if (piece.length() >= minLength) {
                surfaces.add(piece);
            }
        }
    }
}
