package com.xiaomi.eagle.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 平台视图模型集合。 */
public final class ViewModels {

    private ViewModels() {
    }

    /** 概览指标卡。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Overview {
        private Long totalComments;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        /** 情感指数 PSI = (好评 - 差评) / (好评 + 差评) * 100%，分母不含中评 */
        private Double psi;
        /** 好评率 = (好评 + 中评 + 差评) 分母口径 */
        private Double goodRate;
        /** 差评率 = (好评 + 中评 + 差评) 分母口径 */
        private Double badRate;
        /** 追评数 */
        private Long appendCount;
        /** 行业均值（同一品类下各机型 PSI 的平均） */
        private Double industryAvgPsi;
        /** 环比：与上一周期 PSI 的差值（百分点） */
        private Double psiChange;
        /** 上一周期 PSI */
        private Double prevPsi;
        /** 环比评论量变化 */
        private Double volumeChange;
    }

    /** 趋势点。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TrendPoint {
        /** 周期标识：日 yyyy-MM-dd / 周 yyyy-ww / 月 yyyy-MM */
        private String period;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Long total;
        private Double psi;
        private Double goodRate;
        private Double badRate;
    }

    /** 排行项。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RankItem {
        private Integer rank;
        /** 目标名称（机型名 / 品类名） */
        private String name;
        /** 目标标识 */
        private String code;
        private Long total;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Double psi;
        private Double goodRate;
        private Double badRate;
    }

    /**
     * 当日舆情排行：首页前 3 名与研判中心完整列表共用这一个只读结果。
     * 排序在服务端完成（差评率降序、差评量破并列），前端不得自行重排冒充排行。
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OpinionRanking {
        /** 报告日（yyyy-MM-dd），窗口固定为当天。 */
        private String date;
        /** 请求未带 date 时为 true，表示用的是数据集 defaultScanDate。 */
        private Boolean defaultDate;
        private OpinionOverview overview;
        private List<OpinionItem> items;
    }

    /** 排行页头指标：只出现一次，全部来自当日统计接口。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OpinionOverview {
        private Long totalComments;
        private Double psi;
        private Double goodRate;
        private Double badRate;
        private Long badCount;
    }

    /** 一条舆情（当天的一个商品）。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OpinionItem {
        private Integer rank;
        private Long productId;
        private String sku;
        private Long total;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Double psi;
        private Double goodRate;
        private Double badRate;
        /** total >= 20；样本不足不得仅凭差评率标严重。 */
        private Boolean sampleOk;
        /** HIGH / WATCH / NORMAL。 */
        private String severity;
        /** 严重 / 关注 / 一般。 */
        private String severityLabel;
        private Integer alertCount;
        /** 该商品当日相关预警的状态原值；无预警为 null。 */
        private String alertStatus;
        /** 当日最突出的 1~2 个差评点；没有负向标签或差评点分散时为空数组，不编标签。 */
        private List<OpinionIssue> topIssues;
        /** 差评点分散（多个标签条数相同）时不再硬挑两个当「主要差评点」。 */
        private Boolean dispersed;
    }

    /** 单个差评点。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OpinionIssue {
        private String tagName;
        private Long negativeCount;
    }

    /** 一级模块占比。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModuleRatio {
        /** 一级模块名 */
        private String module;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Long total;
        /** 占比 = 该模块相关评论数 / 总评论数 */
        private Double ratio;
    }

    /** 聚焦点（讨论最集中的标签点）。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FocusPoint {
        private Long tagId;
        private String tagName;
        /** 完整路径：一级 / 二级 / 三级 / 四级 */
        private String tagPath;
        private Integer level;
        private Long total;
        private Long negativeCount;
        private Double ratio;
        /** 负向占比，用于「差评扎堆」识别 */
        private Double negativeRatio;
    }

    /** 标签树节点（桑基 / 旭日图数据）。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TagNode {
        private String name;
        private Long value;
        private List<TagNode> children;
    }

    /** 渠道对比。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChannelCompare {
        private String channel;
        private Long total;
        private Double psi;
        private Double goodRate;
        private Double badRate;
    }

    /** 评论视图（明细下钻）。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CommentView {
        private Long id;
        private String platformCommentId;
        private String content;
        private Integer score;
        private String sentimentLabel;
        private Integer sentiment;
        private String sku;
        private String productTitle;
        private String brandName;
        private String categoryName;
        private String channelName;
        private Boolean appended;
        private LocalDateTime publishTime;
        private List<String> tags;
    }

    /** 口碑搜索结果。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SearchResult {
        private Long total;
        private Long goodCount;
        private Long midCount;
        private Long badCount;
        private Double psi;
        private List<CommentView> records;
        /** 命中关键词的高亮片段 */
        private List<String> highlights;
    }

    /** 预警规则视图。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AlertRuleView {
        private Long id;
        private String name;
        private String ruleType;
        private Double threshold;
        private Integer windowDays;
        private String dimension;
        private Long targetId;
        private String targetName;
        private String level;
        private String notifyChannel;
        private Integer cooldownMinutes;
        private Integer minSample;
        private Boolean enabled;
        private String description;
    }

    /** 预警记录视图。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AlertRecordView {
        private Long id;
        private Long ruleId;
        private String ruleName;
        private String dimension;
        private String targetName;
        private String metricName;
        private Double metricValue;
        private Double threshold;
        private String level;
        private String message;
        private String status;
        private LocalDateTime createdAt;
        private LocalDateTime handledAt;
        private String handledBy;
        private String handleNote;
        private String owner;
        private String factSnapshot;
        private String ruleSnapshot;
        private java.time.LocalDate windowStart;
        private java.time.LocalDate windowEnd;
        private String alertType;
        private Long version;
    }

    /** 采集任务视图。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CrawlTaskView {
        private Long id;
        private String taskNo;
        private String taskType;
        private String platform;
        private String targetUrl;
        private String targetKey;
        private String productTitle;
        private String status;
        private Integer totalCount;
        private Integer successCount;
        private Integer failCount;
        private String message;
        private LocalDateTime createdAt;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;
    }


    /** 演示数据集视图。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DatasetView {
        private String industry;
        private Boolean simulated;
        private String datasetVersion;
        private Long commentCount;
        private Long productCount;
        private Long categoryCount;
        private Long tagCount;
        private java.time.LocalDate startDate;
        private java.time.LocalDate endDate;
        private java.time.LocalDate defaultStartDate;
        private java.time.LocalDate defaultEndDate;
        private java.time.LocalDate defaultScanDate;
        /** 数据集处理是否结束：日报就绪判断不能用「有没有数据」代替它。 */
        private Boolean completed;
    }

    /** 预警扫描结果。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ScanResult {
        private java.time.LocalDate scanDate;
        private int created;
        private int existing;
        private int skipped;
        private String message;
    }

    /** 筛选器可选项。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FilterOptions {
        private List<Option> categories;
        private List<Option> brands;
        private List<Option> channels;
        private List<Option> skus;
        private List<Option> modules;
        private List<Option> tags;
    }

    /** 通用选项。 */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Option {
        private Long id;
        private String name;
        private String code;
        private Long parentId;
        private Integer level;
        private Map<String, Object> extra;
    }
}
