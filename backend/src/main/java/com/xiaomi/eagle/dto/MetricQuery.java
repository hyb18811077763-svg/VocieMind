package com.xiaomi.eagle.dto;

import lombok.Data;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDate;

/**
 * 平台统一的筛选条件。
 *
 * <p>对应 PRD 的「渠道 + 周期 + 品类 / 机型」筛选条，Controller → Service → DAO 全链路共用。
 */
@Data
public class MetricQuery {

    /** 一级 / 二级 / 三级品类 ID，会自动下钻包含所有子品类 */
    private Long categoryId;
    /** 品牌 ID */
    private Long brandId;
    /** 商品 ID */
    private Long productId;
    /** 标准机型名（精确匹配） */
    private String sku;
    /** 渠道 ID */
    private Long channelId;
    /** 统计周期：day / week / month */
    private String period = "day";
    /** 周期数（趋势图点数） */
    private Integer periods = 30;

    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate startDate;
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate endDate;

    /** 环比：向前平移的周期数，默认 1 */
    private Integer compareWindows = 1;

    private Integer sentiment;

    /**
     * 数据集标识（如 {@code ds:美妆:demo}）。
     *
     * <p>由服务端确定并贯穿看板、评论列表、AI 查询、日报与预警；请求里没带时按配置的
     * 演示数据集兜底，绝不跨数据集混算。
     */
    private String datasetKey;

    /**
     * 导入批次号（如 {@code IMP-20261121162638-ea952e}）。
     *
     * <p>导入页「查评论」用它把范围收窄到某一批；ES 里对应 keyword 字段 {@code batchNo}。
     * 未带批次时按数据集 + 日期范围取数。
     */
    private String batchNo;

    /** 评论正文关键词（进入统一查询构造器） */
    private String keyword;

    /** 标签 ID（含子孙标签） */
    private Long tagId;

    /**
     * 平台筛选（逗号分隔可多值）。
     *
     * <p>看板的「平台」维度读的是 ES 的 {@code source} 关键字（索引里没有 platform 字段），
     * 所以这里必须落到 {@code source} 上；别再拿它跟渠道 {@code channelId} 混用——
     * 渠道是关系库的 channel_id，平台是评论来源串，两者不是一回事。
     */
    private String platform;


    /** 是否包含中评参与 PSI 分母 —— 按口径固定为 false（中评不进 PSI 分母） */
    public boolean psiExcludeNeutral() {
        return true;
    }
}
