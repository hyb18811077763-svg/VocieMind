package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.query.QueryContext;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * G2 的 L6 端口：授权、商品解析、冻结 QueryContext。
 *
 * <p>为什么不让内核直接拼 ES DSL：可信商品范围、权限、指标口径、策略版本、预算、搜索视图
 * 都只能由 L6 决定；内核只负责把结果固定下来，之后任何一层都不得重新解释范围。
 *
 * <p>商品来源有两条：请求里显式给的 {@code sku}，以及从自然语言问题里识别出的商品词
 * （sku / spu / 系列 / 别名）。只有两条都解不出商品时，G2 才允许「无 QueryContext」，
 * 而那种回答必须在 G4 里被标成 UNVERIFIED 并降级——旧引擎的数字不能当可信值交付。
 */
public interface AiProductScopePort {

    /** 数据集授权；不在白名单抛 403（BusinessException）。 */
    String authorize(String datasetKey);

    /**
     * 按 sku 解析商品。未找到/歧义都必须带真实候选，不能只回一句「查不到」。
     */
    Resolution resolveSku(String sku);

    /**
     * 从问题里识别商品（sku / spu / 系列 / 别名），复用 L6 的 {@code ProductService}。
     *
     * <p>默认返回 empty：老实现不改也能编译，但那就等于「问题里从不识别商品」，
     * 内核会把这类请求判成无可信范围并降级。
     */
    default Optional<Resolution> resolveMentioned(String question) {
        return Optional.empty();
    }

    /** 用已确认的单个 sku 打开 QueryContext；失败返回 empty，内核据此走「无商品上下文」路径。 */
    Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                       LocalDate startDate, LocalDate endDate);

    /**
     * 用命中的商品目标打开上下文：系列/SPU 命中多个 sku 时不能被压成第一个 sku，
     * 否则「系列口径」会被悄悄换成「单品口径」。默认退化为按首个 sku 打开，兼容旧实现。
     */
    default Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                               LocalDate startDate, LocalDate endDate) {
        String sku = target == null || target.skus().isEmpty() ? null : target.skus().get(0);
        return openContext(requestId, datasetKey, sku, startDate, endDate);
    }

    /**
     * 带平台筛选打开上下文：平台为空 = 不限。默认忽略平台以兼容旧实现，
     * 但实现了 L6 的端口必须真正把它送进 QueryContext——否则「切了平台筛选数字不变」。
     */
    default Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                               LocalDate startDate, LocalDate endDate, List<String> platforms) {
        return openContext(requestId, datasetKey, target, startDate, endDate);
    }

    /** 命中的商品目标：命中方式 + 原始词面 + 解析出的 sku 集合。 */
    record ProductTarget(String kind, String term, List<String> skus) {

        public static final String SKU = "SKU";

        public ProductTarget {
            kind = kind == null || kind.isBlank() ? SKU : kind.trim().toUpperCase(Locale.ROOT);
            skus = skus == null ? List.of() : List.copyOf(skus);
        }

        public static ProductTarget ofSku(String sku) {
            return new ProductTarget(SKU, sku, sku == null || sku.isBlank() ? List.of() : List.of(sku));
        }

        /** L6 查询只接受一个定位值：优先原始词面，其次首个 sku。 */
        public String value() {
            if (term != null && !term.isBlank()) {
                return term.trim();
            }
            return skus.isEmpty() ? null : skus.get(0);
        }
    }

    /**
     * 商品解析结果。{@code kind}/{@code term} 记录「命中方式与词面」，用于后续用同一语义打开上下文。
     */
    record Resolution(boolean found, boolean ambiguous, List<String> skus, List<String> candidates,
                      String reason, String kind, String term) {

        public Resolution {
            skus = skus == null ? List.of() : List.copyOf(skus);
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
            kind = kind == null || kind.isBlank() ? ProductTarget.SKU : kind.trim().toUpperCase(Locale.ROOT);
        }

        public static Resolution found(List<String> skus, String reason) {
            return found(ProductTarget.SKU, firstOf(skus), skus, reason);
        }

        public static Resolution found(String kind, String term, List<String> skus, String reason) {
            return new Resolution(true, false, skus, List.of(), reason, kind, term);
        }

        public static Resolution missing(List<String> candidates, String reason) {
            return new Resolution(false, false, List.of(), candidates, reason, ProductTarget.SKU, null);
        }

        public static Resolution missing(String kind, String term, List<String> candidates, String reason) {
            return new Resolution(false, false, List.of(), candidates, reason, kind, term);
        }

        public static Resolution ambiguous(List<String> candidates, String reason) {
            return new Resolution(false, true, List.of(), candidates, reason, ProductTarget.SKU, null);
        }

        public static Resolution ambiguous(String kind, String term, List<String> candidates, String reason) {
            return new Resolution(false, true, List.of(), candidates, reason, kind, term);
        }

        public ProductTarget target() {
            return new ProductTarget(kind, term, skus);
        }

        private static String firstOf(List<String> skus) {
            return skus == null || skus.isEmpty() ? null : skus.get(0);
        }
    }
}
