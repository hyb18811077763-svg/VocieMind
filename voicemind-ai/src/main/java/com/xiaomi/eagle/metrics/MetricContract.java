package com.xiaomi.eagle.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 指标契约：T / C / N / K / Q 五个基础计数 + 情感四项 + 情感指数 PSI + 五个派生比率。
 *
 * <p>为什么要契约类而不是在 service 里散着算：
 * <ul>
 *   <li>每个派生指标有<b>独立 metricId</b>（{@code N/C} 与 {@code N/T} 是两件事，
 *       前者分母是「情感已确认」，后者分母是「全部有效评论」）；</li>
 *   <li>定义、分子、分母、版本一起冻结进 {@link com.xiaomi.eagle.query.QueryContext}，
 *       报告引用历史数字时能追溯当时的口径；</li>
 *   <li>「不可除」在契约层就写明分母，service 只负责在分母为零时返回 N/A。</li>
 * </ul>
 *
 * <pre>
 *   T          有效评论数          范围内未删除评论（含未确认情感）
 *   C          情感已确认           sentiment ∈ {1,0,-1}（含已确认中性）
 *   N          确认负面             sentiment = -1
 *   K          完整标签负面         负面 且 至少命中一个四级（叶子）标签
 *   Q          指定标签命中         范围内命中给定 tagId 集合的评论（去重）
 *   POSITIVE   正向情感数           sentiment = 1
 *   NEUTRAL    中性情感数           sentiment = 0（已确认中性，不是未确认）
 *   NEGATIVE   负向情感数           sentiment = -1（与 N 同源，别名口径）
 *   UNCONFIRMED 未确认情感数        T - C（情感字段缺失，只在 T、C 都可用时计算）
 *   PSI        情感指数             (POSITIVE - NEGATIVE) / (POSITIVE + NEGATIVE) × 100
 *   N/C、N/T、Q/K、Q/N、P/C        五个派生比率（百分点，两位小数）
 * </pre>
 *
 * <p>为什么情感三分类必须是独立一等指标：{@code 好评 = C - N}、{@code 中评 = T - C}
 * 在「C 含已确认中性」之后会把中性混进好评、把未确认混进中评（正向 1、中性 1、负向 1、
 * 未确认 2 会算成好评 2/中评 2，而真值是 1/1）。问答与看板共用这份 sentiment 分桶，
 * 不变量 {@code POSITIVE + NEUTRAL + NEGATIVE == C}、{@code C + UNCONFIRMED == T} 由 G4 校验。
 */
public final class MetricContract {

    /**
     * 契约版本：任何口径变化都必须升版本，历史结论才不会静默改义。
     * <p>v2：C 改为「情感已确认（含中性）」，新增 POSITIVE/NEUTRAL/NEGATIVE/UNCONFIRMED/P-C。
     * <p>v3：新增一等指标 {@code PSI}（情感指数）。分子分母都来自 v2 的 sentiment 分桶
     * （POSITIVE / NEGATIVE），与 T/C/N 同一次聚合、同一 resultVersion。
     *
     * <p><b>兼容说明（v2 → v3）</b>：v2 及更早的日报/旧引擎里也出现过名为 {@code psi} 的字段，
     * 其分子是 {@code good = C - N}（把已确认中性算进好评）、分母是 {@code good + bad}。
     * 只要范围内有已确认中性两种口径就会分叉：P=2 / M=2 / N=1 时旧口径是
     * {@code (4-1)/(4+1)=60.00}，新口径是 {@code (2-1)/(2+1)=33.33}。
     * 新口径只在 {@code POSITIVE / NEGATIVE} 上做除法，不再读 {@code C - N}。
     * 已发布日报保存在快照里、继续按当时的 {@code metricContractVersion} 解读，<b>不回写</b>；
     * 看板与问答统一走 {@code PSI}。
     */
    public static final String VERSION = "l6-metric-contract-v3";

    private MetricContract() {
    }

    /**
     * 指标种类：
     * <ul>
     *   <li>{@link #COUNT}：ES 聚合出来的计数；</li>
     *   <li>{@link #RATIO}：一个计数 ÷ 另一个计数（分母 0 → N/A）；</li>
     *   <li>{@link #INDEX}：带符号的指数，分子分母是「同名计数之差 / 同名计数之和」，
     *       例如 PSI = (P − N) ÷ (P + N) × 100。它不能塞进 RATIO：RATIO 的契约是
     *       {@code numerator/denominator} 两个 metricId，PSI 的分母是两个 metricId 之和。</li>
     * </ul>
     */
    public enum Kind {
        COUNT, RATIO, INDEX
    }

    public enum MetricId {
        T("T", "有效评论数", Kind.COUNT, null, null,
                "范围内未删除评论数（含情感未确认）"),
        C("C", "情感已确认数", Kind.COUNT, null, null,
                "sentiment ∈ {1,0,-1} 的评论数（含已确认中性）"),
        N("N", "确认负面数", Kind.COUNT, null, null,
                "sentiment = -1 的评论数"),
        K("K", "完整标签负面数", Kind.COUNT, null, null,
                "负面且至少命中一个四级标签的评论数"),
        Q("Q", "指定标签命中数", Kind.COUNT, null, null,
                "命中指定 tagId 集合的评论数（需传 tagIds）"),
        POSITIVE("POSITIVE", "正向情感数", Kind.COUNT, null, null,
                "sentiment = 1 的评论数（同一份 sentiment 分桶，不用 C-N 推导）"),
        NEUTRAL("NEUTRAL", "中性情感数", Kind.COUNT, null, null,
                "sentiment = 0 的已确认中性评论数（不是未确认）"),
        NEGATIVE("NEGATIVE", "负向情感数", Kind.COUNT, null, null,
                "sentiment = -1 的评论数（与 N 同源）"),
        UNCONFIRMED("UNCONFIRMED", "未确认情感数", Kind.COUNT, null, null,
                "T - C：情感字段缺失的评论数，只在 T、C 均 OK 时计算"),
        /**
         * 情感指数：与 sentiment 分桶同源同版本，(P − N) ÷ (P + N) × 100。
         * <p>三种「没有数」必须分开：P+N=0（全中性/全未确认/无评论）→ ZERO + null（显示 N/A）；
         * 聚合缺失/分片失败/超时 → UNKNOWN + reason；P=N&gt;0 → 真实 0.00（不是 N/A）。
         */
        PSI("PSI", "情感指数 PSI", Kind.INDEX, POSITIVE, NEGATIVE,
                "PSI =（POSITIVE − NEGATIVE）÷（POSITIVE + NEGATIVE）× 100；分母=0 → N/A，不是 0%",
                "(P − N) ÷ (P + N) × 100",
                "sentiment=1 记正向、sentiment=-1 记负向（中性/未确认不进分子分母），"
                        + "与 T/C/N 同一次聚合、同一 resultVersion"),
        RATIO_N_C("N/C", "确认负面率（分母=已确认）", Kind.RATIO, N, C,
                "N ÷ C；分母为零 → N/A，绝不返回 0"),
        RATIO_N_T("N/T", "负面占全量比", Kind.RATIO, N, T,
                "N ÷ T；分母为零 → N/A"),
        RATIO_Q_K("Q/K", "指定标签占完整标签负面比", Kind.RATIO, Q, K,
                "Q ÷ K；K 为零 → N/A"),
        RATIO_Q_N("Q/N", "指定标签占确认负面比", Kind.RATIO, Q, N,
                "Q ÷ N；N 为零 → N/A"),
        RATIO_P_C("P/C", "正面率（分母=已确认）", Kind.RATIO, POSITIVE, C,
                "POSITIVE ÷ C；C 为零（全未确认/空范围）→ N/A，绝不写成 0%");

        private final String id;
        private final String displayName;
        private final Kind kind;
        private final MetricId numerator;
        private final MetricId denominator;
        private final String definition;
        private final String formula;
        private final String note;

        MetricId(String id, String displayName, Kind kind, MetricId numerator, MetricId denominator,
                 String definition) {
            this(id, displayName, kind, numerator, denominator, definition, null, null);
        }

        MetricId(String id, String displayName, Kind kind, MetricId numerator, MetricId denominator,
                 String definition, String formula, String note) {
            this.id = id;
            this.displayName = displayName;
            this.kind = kind;
            this.numerator = numerator;
            this.denominator = denominator;
            this.definition = definition;
            this.formula = formula;
            this.note = note;
        }

        public String id() {
            return id;
        }

        public String displayName() {
            return displayName;
        }

        public Kind kind() {
            return kind;
        }

        public MetricId numerator() {
            return numerator;
        }

        public MetricId denominator() {
            return denominator;
        }

        public String definition() {
            return definition;
        }

        /** 展示用公式（如 {@code (P − N) ÷ (P + N) × 100}）；只有 INDEX/RATIO 这类派生量才有。 */
        public String formula() {
            return formula;
        }

        /** 口径补充说明（前端脚注 / 问答引用），没有就是 null。 */
        public String note() {
            return note;
        }

        public boolean ratio() {
            return kind == Kind.RATIO;
        }

        /** 带符号指数（如 PSI）：不能用 RATIO 的分子分母模型算，由 service 单独实现。 */
        public boolean index() {
            return kind == Kind.INDEX;
        }
    }

    /** 默认看板口径：核心计数 + 两个最常用比率。 */
    public static List<MetricId> defaults() {
        return List.of(MetricId.T, MetricId.C, MetricId.N, MetricId.RATIO_N_T, MetricId.RATIO_N_C);
    }

    /** 已确认情感分布 + 未确认：问答与看板取同一份，禁止再用 C-N / T-C 推导。 */
    public static List<MetricId> sentimentDistribution() {
        return List.of(MetricId.POSITIVE, MetricId.NEUTRAL, MetricId.NEGATIVE, MetricId.UNCONFIRMED);
    }

    /**
     * 宽松解析：接受 {@code T}、{@code N/C}、{@code RATIO_N_C}、{@code ratio-n-c}。
     * 未知 id 抛 IllegalArgumentException（宁可 400，也不静默返回别的指标）。
     */
    public static MetricId parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("metricId 不能为空");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        for (MetricId id : MetricId.values()) {
            if (id.name().equals(normalized) || id.id.equals(normalized)
                    || id.id.replace("/", "_").equals(normalized)) {
                return id;
            }
        }
        throw new IllegalArgumentException("未知指标：" + raw + "，支持 " + List.of(MetricId.values()));
    }

    public static List<MetricId> parseAll(List<String> raws) {
        if (raws == null || raws.isEmpty()) {
            return defaults();
        }
        List<MetricId> ids = new ArrayList<>();
        for (String raw : raws) {
            MetricId id = parse(raw);
            if (!ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    /** 契约快照：报告/AI 引用时连同版本一起返回。 */
    public static Map<String, String> definitions() {
        Map<String, String> map = new java.util.LinkedHashMap<>();
        for (MetricId id : MetricId.values()) {
            map.put(id.id, id.definition);
        }
        return map;
    }
}
