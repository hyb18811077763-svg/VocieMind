package com.xiaomi.eagle.query;

import com.xiaomi.eagle.common.BusinessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 商品解析：sku / spu / 系列名 / 别名 → 标准 sku 集合。
 *
 * <p>解析规则（顺序即优先级，但只在 auto 模式下依次尝试）：
 * <ol>
 *   <li><b>sku</b>：dim_product.sku 或 external_sku_id 精确匹配（忽略大小写）；</li>
 *   <li><b>别名</b>：cfg_source_id_map 里已确认的 PRODUCT/SKU/ALIAS 行；</li>
 *   <li><b>SPU / 系列</b>：cfg_source_id_map 的 SPU/SERIES 行 + 配置里的已确认分组
 *       （{@code eagle.query.series.*}，PENDING_VERIFY）。</li>
 * </ol>
 *
 * <p>绝不按 sku 前缀「猜一个」：一个值命中多个解释时返回 {@link ProductResolution.Status#AMBIGUOUS}
 * 与真实候选；一个都没命中返回 NOT_FOUND，候选只作为「你是不是想查这些」的线索。
 *
 * <p>status 不参与过滤：下架/历史商品仍可查历史，只在 {@code historical} 上标注。
 */
@Service
public class ProductService {

    private final ProductCatalogPort catalog;
    private final QueryProperties properties;

    public ProductService(ProductCatalogPort catalog, QueryProperties properties) {
        this.catalog = catalog;
        this.properties = properties;
    }

    /** 数据集授权：不在白名单直接 403（读链路也不能跨租户）。 */
    public String requireAuthorized(String datasetKey) {
        String key = datasetKey == null || datasetKey.isBlank() ? properties.getDatasetKey() : datasetKey.trim();
        List<String> allowed = properties.getAllowedDatasetKeys();
        if (allowed == null || allowed.isEmpty() || !allowed.contains(key)) {
            throw new BusinessException(403, "数据集不在授权范围内：" + key);
        }
        return key;
    }

    public ProductResolution resolve(ProductQuery query) {
        Snapshot snapshot = snapshot();
        String value = query.value();
        Map<ProductQuery.Kind, Set<String>> matches = new LinkedHashMap<>();
        matches.put(ProductQuery.Kind.SKU, skuMatches(snapshot, value));
        matches.put(ProductQuery.Kind.ALIAS,
                aliasMatches(snapshot, value, Set.of("PRODUCT", "SKU", "ALIAS")));
        matches.put(ProductQuery.Kind.SPU, groupMatches(snapshot, value, "SPU"));
        matches.put(ProductQuery.Kind.SERIES, groupMatches(snapshot, value, "SERIES"));

        if (query.kind() != ProductQuery.Kind.AUTO) {
            Set<String> hit = matches.get(query.kind());
            if (hit.isEmpty()) {
                return ProductResolution.notFound(query.kind() + " 不存在：" + value
                        + availableHint(snapshot, query.kind()), suggestions(snapshot, value));
            }
            if (isSingleProductKind(query.kind()) && hit.size() > 1) {
                return ProductResolution.ambiguous("别名 " + value + " 指向 " + hit.size()
                        + " 个不同 sku，必须人工确认后指定 sku 查询", candidates(snapshot, hit, query.kind().name()));
            }
            return ProductResolution.resolved(toKind(query.kind()), views(snapshot, hit),
                    describe(query.kind(), value, hit.size()));
        }

        Map<ProductQuery.Kind, Set<String>> nonEmpty = new LinkedHashMap<>();
        matches.forEach((kind, set) -> {
            if (!set.isEmpty()) {
                nonEmpty.put(kind, set);
            }
        });
        if (nonEmpty.isEmpty()) {
            return ProductResolution.notFound("未找到匹配的商品：" + value, suggestions(snapshot, value));
        }
        Set<String> distinct = new LinkedHashSet<>();
        nonEmpty.values().forEach(distinct::addAll);
        Set<Set<String>> interpretations = new LinkedHashSet<>(nonEmpty.values());
        if (interpretations.size() > 1) {
            return ProductResolution.ambiguous(value + " 同时命中 " + nonEmpty.keySet()
                    + " 多种解释（sku 集合不一致），请显式指定类型", candidates(snapshot, distinct, "AUTO"));
        }
        ProductQuery.Kind kind = nonEmpty.keySet().iterator().next();
        return ProductResolution.resolved(toKind(kind), views(snapshot, distinct),
                describe(kind, value, distinct.size()));
    }

    /**
     * 全部商品范围：把当前维表里的商品全集解析成显式 sku 集合。
     *
     * <p>为什么必须显式列出而不能「不加 sku 过滤」：ES 的 baseQuery 在没有 sku 条件时
     * 只按 datasetKey 过滤，等于把数据集里所有商品（含未授权/已删除的脏数据）都算进来。
     * 空集合更危险——空 terms 会被优化成 match_all。所以这里要么给全集，要么显式拒绝。
     *
     * <p>{@code status} 仍然不参与过滤：下架商品的历史评论属于范围，藏起来只是自欺欺人。
     */
    public ProductResolution resolveAll() {
        Snapshot snapshot = snapshot();
        Set<String> skus = new LinkedHashSet<>();
        for (ProductCatalogPort.Row row : snapshot.products()) {
            if (row.sku() != null && !row.sku().isBlank()) {
                skus.add(row.sku());
            }
        }
        if (skus.isEmpty()) {
            return ProductResolution.notFound(
                    "当前数据集没有可查询的商品（全部商品模式不会退化成无限制查询）", List.of());
        }
        return ProductResolution.resolved(ProductResolution.MatchKind.NONE, views(snapshot, skus),
                "全部商品 → " + skus.size() + " 个 sku");
    }

    /** 同级商品（同一 SPU/系列分组内的其他 sku），用于「同级多商品对比」。 */
    public List<ProductResolution.SkuView> peers(String sku) {
        Snapshot snapshot = snapshot();
        for (Map.Entry<String, List<String>> entry : seriesGroups(snapshot).entrySet()) {
            if (entry.getValue().stream().anyMatch(s -> s.equalsIgnoreCase(sku))) {
                return views(snapshot, new LinkedHashSet<>(entry.getValue()));
            }
        }
        return List.of();
    }

    public List<String> seriesNames() {
        return new ArrayList<>(seriesGroups(snapshot()).keySet());
    }

    // ------------------------------------------------------------------ 内部

    private boolean isSingleProductKind(ProductQuery.Kind kind) {
        return kind == ProductQuery.Kind.SKU || kind == ProductQuery.Kind.ALIAS;
    }

    private ProductResolution.MatchKind toKind(ProductQuery.Kind kind) {
        return switch (kind) {
            case SKU -> ProductResolution.MatchKind.SKU;
            case ALIAS -> ProductResolution.MatchKind.ALIAS;
            case SPU -> ProductResolution.MatchKind.SPU;
            case SERIES -> ProductResolution.MatchKind.SERIES;
            case AUTO -> ProductResolution.MatchKind.NONE;
        };
    }

    private String describe(ProductQuery.Kind kind, String value, int size) {
        return kind + " 命中 " + value + " → " + size + " 个 sku";
    }

    private Set<String> skuMatches(Snapshot snapshot, String value) {
        Set<String> hits = new LinkedHashSet<>();
        for (ProductCatalogPort.Row row : snapshot.products()) {
            if (equalsIgnoreCase(row.sku(), value) || equalsIgnoreCase(row.externalSkuId(), value)) {
                hits.add(row.sku());
            }
        }
        return hits;
    }

    private Set<String> aliasMatches(Snapshot snapshot, String value, Set<String> entityTypes) {
        Set<String> hits = new LinkedHashSet<>();
        for (ProductCatalogPort.AliasRow alias : snapshot.aliases()) {
            if (!entityTypes.contains(upper(alias.entityType())) || !equalsIgnoreCase(alias.sourceId(), value)) {
                continue;
            }
            ProductCatalogPort.Row row = snapshot.byId(alias.localId());
            if (row != null) {
                hits.add(row.sku());
            }
        }
        return hits;
    }

    /** SPU / 系列：别名表里的分组行 + 配置里的已确认分组。 */
    private Set<String> groupMatches(Snapshot snapshot, String value, String entityType) {
        Set<String> hits = new LinkedHashSet<>(aliasMatches(snapshot, value, Set.of(entityType)));
        for (Map.Entry<String, List<String>> entry : seriesGroups(snapshot).entrySet()) {
            if (equalsIgnoreCase(entry.getKey(), value)) {
                hits.addAll(entry.getValue());
            }
        }
        return hits;
    }

    private Map<String, List<String>> seriesGroups(Snapshot snapshot) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        if (properties.getSeries() != null) {
            properties.getSeries().forEach((name, skus) -> {
                if (name != null && !name.isBlank() && skus != null && !skus.isEmpty()) {
                    // 必须建可变列表：下面还会往同一组里追加别名命中的 sku
                    groups.put(name.trim(), new ArrayList<>(skus.stream().map(String::trim)
                            .filter(s -> !s.isEmpty()).toList()));
                }
            });
        }
        for (ProductCatalogPort.AliasRow alias : snapshot.aliases()) {
            String type = upper(alias.entityType());
            if (!"SERIES".equals(type) && !"SPU".equals(type)) {
                continue;
            }
            ProductCatalogPort.Row row = snapshot.byId(alias.localId());
            if (row != null && alias.sourceId() != null && !alias.sourceId().isBlank()) {
                groups.computeIfAbsent(alias.sourceId().trim(), k -> new ArrayList<>()).add(row.sku());
            }
        }
        return groups;
    }

    private List<ProductResolution.SkuView> views(Snapshot snapshot, Set<String> skus) {
        List<ProductResolution.SkuView> views = new ArrayList<>();
        for (String sku : skus) {
            ProductCatalogPort.Row row = snapshot.bySku().get(lower(sku));
            if (row == null) {
                // 别名指向的商品已被删除：保留 sku 并标注，便于发现脏映射
                views.add(new ProductResolution.SkuView(sku, null, "UNKNOWN", true, null));
            } else {
                views.add(ProductResolution.SkuView.of(row.sku(), row.title(), row.status(), row.id()));
            }
        }
        return views;
    }

    private List<ProductResolution.Candidate> candidates(Snapshot snapshot, Set<String> skus, String matchedBy) {
        List<ProductResolution.Candidate> list = new ArrayList<>();
        for (ProductResolution.SkuView view : views(snapshot, skus)) {
            list.add(new ProductResolution.Candidate(view.sku(), view.title(), view.status(), matchedBy,
                    "命中方式 " + matchedBy));
        }
        return list;
    }

    private List<ProductResolution.Candidate> suggestions(Snapshot snapshot, String value) {
        String needle = lower(value);
        return snapshot.products().stream()
                .filter(row -> lower(row.sku()).contains(needle)
                        || lower(row.title() == null ? "" : row.title()).contains(needle))
                .sorted(Comparator.comparing(ProductCatalogPort.Row::sku))
                .limit(10)
                .map(row -> new ProductResolution.Candidate(row.sku(), row.title(), row.status(), "SUGGESTION",
                        "sku/title 含该片段，未确认，不自动采用"))
                .toList();
    }

    private String availableHint(Snapshot snapshot, ProductQuery.Kind kind) {
        if (kind == ProductQuery.Kind.SERIES || kind == ProductQuery.Kind.SPU) {
            List<String> names = new ArrayList<>(seriesGroups(snapshot).keySet());
            return "；已确认的系列/SPU 别名：" + names;
        }
        return "";
    }

    private Snapshot snapshot() {
        return new Snapshot(catalog.products(), catalog.aliases());
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String upper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    /** 一次性快照：解析过程中维表不再读第二次，避免别名与商品表版本不一致。 */
    private record Snapshot(List<ProductCatalogPort.Row> products, List<ProductCatalogPort.AliasRow> aliases) {
        Snapshot {
            products = products == null ? List.of() : List.copyOf(products);
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }

        Map<String, ProductCatalogPort.Row> bySku() {
            Map<String, ProductCatalogPort.Row> map = new LinkedHashMap<>();
            for (ProductCatalogPort.Row row : products) {
                map.putIfAbsent(lower(row.sku()), row);
            }
            return map;
        }

        ProductCatalogPort.Row byId(Long id) {
            if (id == null) {
                return null;
            }
            for (ProductCatalogPort.Row row : products) {
                if (id.equals(row.id())) {
                    return row;
                }
            }
            return null;
        }
    }
}
