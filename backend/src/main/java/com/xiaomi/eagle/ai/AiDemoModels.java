package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.ViewModels;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** AI 演示接口的响应模型。数字字段只放统计接口返回值，不放模型结果。 */
public final class AiDemoModels {

    private AiDemoModels() {
    }

    /** 自动报告 / 简报。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReportResponse {
        private String type;
        private LocalDate startDate;
        private LocalDate endDate;
        private Boolean simulated;
        private Metrics metrics;
        private Comparison comparison;
        private List<SkuStat> skuComparison;
        private List<ViewModels.TrendPoint> trend;
        private List<ViewModels.FocusPoint> focusPoints;
        private List<Quote> quotes;
        private List<AlertBrief> alerts;
        /** 三张结论卡：标题 + 说明来自模型，数字字段来自接口。 */
        private Insights insights;
        private List<Source> sources;
        private Boolean corrected;
        /** 是否读自 H2 缓存（GET 命中，或 POST refresh=false 命中）。 */
        private Boolean cached;
        /** 该份内容的生成时间（缓存命中时是首次生成时间）。 */
        private LocalDateTime generatedAt;
        /** 首页一行入口的结论：接口数字拼接，不让模型再写一句。 */
        private String headline;
        /** 首页轮播用的三条短要点，全部由接口事实拼接。 */
        private List<String> headlines;
        /** OK / MODEL_UNAVAILABLE */
        private String status;
        /** 与 status 同义，供前端直接判断。 */
        private String modelStatus;
        private String modelError;
        private String disclaimer;
    }

    /** 报告固定指标：全部来自 /api/dashboard/overview。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Metrics {
        private Long totalComments;
        private Double psi;
        private Double goodRate;
        private Double badRate;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
    }

    /** 对比期：前一日（日报）或上一自然周（周报）。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Comparison {
        private String previousDate;
        private Metrics previous;
        private Metrics today;
        /** 对比期是否存在（数据集区间内）。 */
        private Boolean available;
    }

    /** 单个 SKU 在同一窗口内的指标，用于商品对比表。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SkuStat {
        private Long productId;
        private String sku;
        private Long total;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Double psi;
        private Double badRate;
        private Boolean priority;
    }

    /** 三张结论卡。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Insights {
        private Priority priority;
        private Change change;
        private Follow follow;
    }

    /** 卡 1：优先处理。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Priority {
        private String title;
        private String body;
        private Long productId;
        private String productName;
        private Double badRate;
        private Double threshold;
        private Long badCount;
        private Long totalComments;
        private Double psi;
        private Boolean alertTriggered;
        private String alertStatus;
        private String alertName;
        /** 预警窗口（如 2026-11-12 至 2026-11-12），避免与简报窗口混淆。 */
        private String alertWindow;
        /** 与同日其他商品的对照说明（由接口数字拼出，不依赖模型）。 */
        private String otherSkuSummary;
    }

    /** 卡 2：整体变化。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Change {
        private String title;
        private String body;
        private String previousDate;
        private Metrics today;
        private Metrics previous;
        /** 平均数是否掩盖单品：优先商品差评率明显高于全盘时为 true。 */
        private Boolean hiddenByAverage;
    }

    /** 卡 3：如何跟进。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Follow {
        private String title;
        private String body;
        private Boolean tagDispersion;
        private Integer negativeTagCount;
        private Long topNegativeCount;
    }

    /** 问答。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QaResponse {
        private String questionId;
        private String question;
        private Map<String, Object> metrics;
        private String answerText;
        private List<Quote> quotes;
        private List<Source> sources;
        private Boolean corrected;
        private Boolean cached;
        private LocalDateTime generatedAt;
        /** OK / MODEL_UNAVAILABLE / NO_DATA */
        private String status;
        private String modelError;
        private String disclaimer;
        /** 跳转用：优先商品 / 预警对象。 */
        private Long productId;
        private String skuName;
        private String windowStart;
        private String windowEnd;
        /** 预警真实状态（接口原值，如 RESOLVED）。 */
        private String alertStatus;
        /** 差评点是否分散，供前端提示「不宜单点归因」。 */
        private Boolean tagDispersion;
    }

    /**
     * 自然语言入口的返回：与 QaResponse 同构，额外带上识别出的 intent 与原话。
     * 不落缓存（每次按问题现算），数字仍全部来自 Java 统计接口。
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NlResponse {
        /**
         * 路由视图：routerVersion/decision/source/scope/tasks/coverage/追问与缺失字段。
         * 旧入口为 null，前端必须能接受缺失该字段的历史消息。
         */
        private com.xiaomi.eagle.ai.routing.RouteModels.RouteView route;
        /** 待澄清计划的持久化副本（只含业务字段与版本），保存进 answer_json 供下一轮合并。 */
        private Map<String, Object> pendingRoute;
        /** 草稿里任务到证据的映射，仅 Java 侧核对覆盖用，不回前端展示。 */
        private Map<String, List<String>> taskEvidence;

        /**
         * 逐项交付：name / label / status / reason / detail。
         * 页面只展示 status 通过的部分，缺失项要能说清「为什么没有」。旧记录为 null。
         */
        private List<Map<String, Object>> deliverables;
        /** Java 生成的趋势序列（type/categories/series），前端只画不算。 */
        private Map<String, Object> chartData;
        /** 标签统计：负向条数、全部负面评论数（占比分母）、占比与该标签差评率。 */
        private List<Map<String, Object>> tagStats;

        /** OVERVIEW / SKU_STATUS / TREND / NEGATIVE_REASON / ALERT_FOLLOW */
        private String intent;
        private String utterance;
        private String question;
        private Map<String, Object> metrics;
        private String headline;
        /** 结论：四段结构第一段。调用方同时把它写进 headline，旧前端不会空白。 */
        private String conclusion;
        /** 风险等级 high / medium / low；无数据时为 null，前端不画徽章。 */
        private String riskLevel;
        /** 依据：2~3 条，每条都要带接口原值。 */
        private List<String> evidencePoints;
        /** 原因分析：1~3 条；没有标签时明说无法判断，不编原因。 */
        private List<String> causes;
        /**
         * 影响：一段话，说明不处理会怎样（安全类扩散、PSI 继续走低、观察目标难达成）。
         * 研判报告的第二段从「原因」升级为「影响」，causes 仍保留给旧前端与历史记录。
         */
        private String impact;
        /** 建议动作：按层（立即 / 短期 / 观察）分组渲染，模型只能从 Java 清单里挑。 */
        private List<AnswerAction> actions;
        /** 固定句「AI 建议，仅供参考，不替代人工决策。」；没有动作时为空。 */
        private String adviceDisclaimer;
        /** 数据回显：指标卡 / 迷你图 / 摘录 / 来源 / 跳转，全部由 Java 组装。 */
        private EvidenceBlock evidence;
        private List<String> points;
        private String answerText;
        private List<Quote> quotes;
        private List<Source> sources;
        private Boolean corrected;
        /** OK / MODEL_UNAVAILABLE / NO_DATA */
        private String status;
        private String modelError;
        /**
         * 本轮走的是哪条链路：agent = 模型先决定调哪个只读工具；rule = 回退规则意图。
         * 不再用这个字段表示 python/java（那是 explanationProvider）。
         */
        private String provider;
        /** 谁写的说明：python / java / template，仅用于排查，前端可忽略。 */
        private String explanationProvider;
        /** 本次查询了哪些工具（规则回退为空）。 */
        private List<ToolCall> toolCalls;
        /** 拒答时给前端的 3 条可点击引导；成功回答为空。 */
        private List<String> suggestedQuestions;
        private String disclaimer;
        private Long productId;
        private String skuName;
        private String windowStart;
        private String windowEnd;
        private String alertStatus;
        private Boolean tagDispersion;
        private LocalDateTime generatedAt;
        /** 实际查询范围（起止日 + 数据集），页面上必须能看出这句话统计的是什么。 */
        private String rangeLabel;
    }

    /** 一次工具调用的轨迹：只有名字、参数、是否成功，不含令牌。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ToolCall {
        private String name;
        private Map<String, Object> arguments;
        private Boolean ok;
        /** 本次工具实际读的是 ES 还是关系库（排查「开关开了但没走索引」用）。 */
        private String dataSource;
    }

    /** 代表性原话（最多 3 条）。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Quote {
        private Long id;
        private String productTitle;
        private String sentimentLabel;
        private String content;
        /** 命中的负向标签（可选）。 */
        private String tagName;
        /** 评论日期 yyyy-MM-dd，来自 publishTime；前端按「商品 · 日期 · 标签」展示，不展示 #id。 */
        private String commentDate;
    }

    /** 取数来源：接口路径与查询条件。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Source {
        private String api;
        private Map<String, Object> query;
    }

    /** 预警摘要。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AlertBrief {
        private Long id;
        private String targetName;
        private String metricName;
        private Double metricValue;
        private Double threshold;
        private String status;
        private LocalDate windowStart;
        private LocalDate windowEnd;
        private String message;
    }

    /**
     * 建议动作。owner / priority / text 是旧字段（旧前端与报告卡还在读），
     * 新增字段全部来自规则库：actionId 是白名单凭据，layer 决定渲染分组，
     * watchMetric / expectedEffect / riskNote 是「建议跟进」小卡要展示的辅行。
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AnswerAction {
        private String actionId;
        /** immediate / short_term / watch。 */
        private String layer;
        /** 立即处理 / 短期优化 / 持续观察；由 Java 按 YAML 的 layers 填。 */
        private String layerLabel;
        private String categoryId;
        private String categoryName;
        /** 不超过 20 字的短标题，前端不再自己截。 */
        private String title;
        private String owner;
        /** 主值 P0 / P1 / P2；旧的 high / medium / low 仅在历史数据里出现。 */
        private String priority;
        private String text;
        /** 为什么触发（安全类 / 占比达标 / 商品级补入）。 */
        private String triggerReason;
        private String watchMetric;
        private String expectedEffect;
        private String riskNote;
    }

    /** 「建议跟进」小卡的紧凑数据：不重复长文案，只放层、部门、优先级、指标与目标。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ActionFollowup {
        private String actionId;
        private String layer;
        private String layerLabel;
        private String title;
        private String owner;
        private String priority;
        private String watchMetric;
        private String expectedEffect;
        private String triggerReason;
    }

    /**
     * 数据回显块。硬规则：这里每个数字都由 Java 统计接口算出，
     * 不从模型句子里反解析，也不让前端自己再算差评率 / PSI / 环比。
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceBlock {
        private String skuName;
        private String windowStart;
        private String windowEnd;
        /** 证据要点（研判报告的「证据」段）；与问答的 evidencePoints 同义，解读与研判共用一块 */
        private List<String> points;
        private List<EvidenceMetric> metrics;
        private List<EvidenceChart> charts;
        private List<Quote> quotes;
        /** 来源行（工具名 + 参数，或规则取数接口），不含令牌与主机名。 */
        private List<String> sources;
        /** 「建议跟进」小卡：没有动作时为空，前端整块不渲染。 */
        private List<ActionFollowup> actionFollowups;
        /** 跟进卡脚注，固定「AI 建议，仅供参考，不替代人工决策。」 */
        private String disclaimer;
        private List<EvidenceLink> links;
    }

    /**
     * 指标卡。delta 为 null 表示前一日没有数据（或越出数据集区间），
     * 这时前端不画箭头，也不用 0 或「—」占位。
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceMetric {
        private String key;
        private String label;
        private Number value;
        private String unit;
        private Number delta;
        private String deltaText;
        /** up = 口碑变好（绿）、down = 变差（红）、neutral = 不着色（评论量）。 */
        private String deltaDirection;
    }

    /** 迷你图：折线用 null 表示当天无数据（图上断点），不要补 0。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceChart {
        private String type;
        private String title;
        private String unit;
        private List<String> categories;
        private List<EvidenceSeries> series;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceSeries {
        private String name;
        private List<Double> data;
    }

    /** 跳转：路由 + query，前端 router.push 直接用。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceLink {
        private String label;
        private String route;
        private Map<String, Object> query;
    }

    // ------------------------------------------------------------------ AI 分析师

    /**
     * 追问上下文：只补商品 / 日期，再带一份「这份研判当时的结论摘要」给模型参考。
     *
     * <p>刻意不存消息列表：每轮提问仍然独立，模型看到的永远只有本轮 text + facts，
     * 不会因为引用了一条历史研判就变成多轮对话记忆。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AskContext {
        /** DAILY_INSIGHT / EXPLAIN。 */
        private String source;
        /** 研判日期（今日研判用日期，解读用目标键 + 日期）。 */
        private String refId;
        private String sku;
        /** 页面当前数据集（如 ds:美妆:demo）；服务端仍会用 DatasetScope 校验，非法即回落默认。 */
        private String datasetKey;
        private LocalDate date;
        private String targetType;
        private String chartKey;
        /**
         * G2 冻结的查询窗口（闭区间自然日）。V2 传入后，旧引擎必须按它取数，
         * 不能再自己按问句解析一遍——否则图表与指标落在两个范围上。旧入口为 null。
         */
        private LocalDate from;
        private LocalDate to;
        /** 页面锁定的平台筛选（空 = 不限）。 */
        private List<String> platforms;
        /** 前端引用条展示用（如「2026-11-12 今日舆情研判」），Java 不依赖它取数。 */
        private String label;
        private String riskLevel;
    }

    /** 今日研判 Top3 的一行：全部由 Java 统计与规则库算出，模型不参与排序。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InsightSku {
        private Integer rank;
        private String sku;
        private Boolean focus;
        private String riskLevel;
        private Long totalComments;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Double badRate;
        private Double psi;
        private Integer alertCount;
        /** 样本是否不少于 20：false 不能排第一，也不能写「最严重」。 */
        private Boolean sampleOk;
        private String reason;
    }

    /**
     * 今日舆情研判（缓存类型 DAILY_INSIGHT）。
     *
     * <p>与旧 ReportResponse 分开：旧简报三卡结构不变，/ai 旧页与首页旧入口不会因为
     * 新结构多出字段而解析失败。数字全部来自 Java，模型只写 summary / evidence / impact。
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DailyInsight {
        private LocalDate date;
        /** 结论：首句点名优先商品，后面是数字与预警线。 */
        private String summary;
        private String riskLevel;
        private List<InsightSku> topSkus;
        /** 规则库入选动作（分层，最多 5 条）。 */
        private List<AnswerAction> actions;
        /** 回显：指标卡 / 迷你图 / 摘录 / 来源 / 建议跟进，供完整研判与追问复用。 */
        private EvidenceBlock evidence;
        private String impact;
        private String adviceDisclaimer;
        private String disclaimer;
        private LocalDateTime generatedAt;
        private Boolean cached;
        /** python = 模型写了通过校验的文字；template = 模板回退。 */
        private String provider;
        private String explanationProvider;
        /** OK / MODEL_UNAVAILABLE / NO_DATA / ERROR。 */
        private String status;
        private String modelError;
        private Boolean simulated;
    }

    /** AI 解读（预警行 / 图表卡）。字段比 DailyInsight 少 Top3，多对象与图表口径。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExplainResponse {
        private String targetType;
        private String targetId;
        private String sku;
        /** 页面当前数据集（如 ds:美妆:demo）；服务端仍会用 DatasetScope 校验，非法即回落默认。 */
        private String datasetKey;
        private LocalDate date;
        private String title;
        private String summary;
        private String riskLevel;
        private String alertLevel;
        private String alertStatus;
        private EvidenceBlock evidence;
        private String impact;
        private List<AnswerAction> actions;
        private String adviceDisclaimer;
        private String disclaimer;
        private LocalDateTime generatedAt;
        private Boolean cached;
        private String provider;
        private String explanationProvider;
        private String status;
        private String modelError;
        private Boolean simulated;
    }
}
