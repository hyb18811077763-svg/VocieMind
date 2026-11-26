package com.xiaomi.eagle.ai;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运营建议规则库（{@code classpath:ai/action-playbook.yml}）的内存结构。
 *
 * <p>为什么用 YAML 而不是数据库表：规则库是会随业务调整的配置（阈值、部门、文案），
 * 放资源文件里改完重启即生效，不需要建表、不用做后台维护页，也不会因为规则变更去动排序代码。
 * 本轮明确不做热更新，避免演示时「改了文件但结果没变」的歧义。
 *
 * <p>字段名与 YAML 键一一对应，缺省值兜底成「空 / 0 / false」，
 * 真正的合法性校验在 {@link ActionPlaybookLoader} 里做，解析类本身不抛业务异常。
 */
@Data
public class ActionPlaybook {

    private String version;
    private String disclaimer;
    private Thresholds thresholds = new Thresholds();
    private Limits limits = new Limits();
    private List<String> departments = new ArrayList<>();
    /** layer 键（immediate / short_term / watch）→ 展示标题与时效。 */
    private Map<String, Layer> layers = new LinkedHashMap<>();
    /** taxonomy id → 标签映射；运行时还会按 name 建一份索引，供 FocusPoint 的 tagName 匹配。 */
    private Map<String, TagMapping> tagMapping = new LinkedHashMap<>();
    private List<Category> categories = new ArrayList<>();

    /** 阈值：集中在这里，动作里只引用，不把数字写散。全部「已定稿，可在 YAML 中调整」。 */
    @Data
    public static class Thresholds {
        /** 安全类出现即触发的最小条数。 */
        private int safetyMinCount = 1;
        /** 大类占当日差评比的阈值（%）。 */
        private double categorySharePct = 20;
        /** 大类当日差评条数阈值。 */
        private long categoryMinCount = 3;
        /** 商品差评率达到预警线的阈值（%），与预置预警一致。 */
        private double skuBadRatePct = 40;
        /** 商品最小样本。 */
        private long skuMinSample = 20;
        /** 观察项的目标差评率（%）。 */
        private double targetBadRatePct = 40;
        private int watchDaysShort = 3;
        private int watchDaysLong = 14;
    }

    /** 截断限额：每层最多 2 条、合计最多 5 条。 */
    @Data
    public static class Limits {
        private int maxPerLayer = 2;
        private int maxTotal = 5;
    }

    @Data
    public static class Layer {
        private String label;
        private String window;
    }

    /** 单个标签节点：一至三级是体系节点，只有四级 NEGATIVE 才 actionable。 */
    @Data
    public static class TagMapping {
        private String name;
        private Integer level;
        private String polarity;
        private String categoryId;
        private boolean actionable;
    }

    @Data
    public static class Category {
        private String id;
        private String name;
        private boolean safety;
        /** 并列时按权重从大到小；权重只在同层同优先级内起作用。 */
        private int weight;
        private List<Action> actions = new ArrayList<>();
    }

    /** 一条动作。actionId 全局唯一，是模型输出白名单的唯一凭据。 */
    @Data
    public static class Action {
        private String actionId;
        private String layer;
        private String owner;
        private String priority;
        /** 不超过 20 字的短标题，给「建议跟进」小卡用，前端不再截断。 */
        private String title;
        private String text;
        private String watchMetric;
        private String expectedEffect;
        private String riskNote;
    }
}
