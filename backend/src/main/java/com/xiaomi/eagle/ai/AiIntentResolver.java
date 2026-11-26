package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.Product;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * 自然语言意图识别：只做规则（关键词 + 预置 questionId），不上模型。
 *
 * <p>五类可枚举意图，识别不了就明确报错，不把原句丢给模型自由发挥。
 * 识别结果只决定「Java 取哪套数」，数字仍由 {@code StatisticsService} 等现有服务算。
 *
 * <p>日期 / 商品 / 品类解析统一交给 {@link AiQueryParser}，与工具接口共用一份口径；
 * 本类只负责关键词分类。
 */
public final class AiIntentResolver {

    public enum Intent {
        OVERVIEW, SKU_STATUS, TREND, NEGATIVE_REASON, ALERT_FOLLOW, RANKING
    }

    /** 识别结果：intent + 取数范围（日期区间、商品、关键词）。 */
    public record Resolution(Intent intent, LocalDate start, LocalDate end,
                             String skuName, Long productId, String keyword, String category) {
    }

    /**
     * 「怎么处理 / 怎么办」是问商品该怎么改，不是问预警该怎么跟：
     * 放在 ALERT 里会把「精华A今天怎么样，该怎么处理？」答成预警跟进，还会顺手触发一次扫描。
     */
    private static final List<String> ALERT_HINTS =
            List.of("预警", "怎么跟", "待办", "处置");
    private static final List<String> REASON_HINTS =
            List.of("抱怨", "槽点", "为什么", "原因", "不满", "投诉", "吐槽", "主要集中", "集中在哪", "哪些问题");
    private static final List<String> TREND_HINTS =
            List.of("趋势", "上升", "下降", "变化", "波动", "走势", "这一周", "本周", "最近");
    private static final List<String> OVERVIEW_HINTS =
            List.of("总览", "整体", "大盘", "全盘", "概况", "本期", "总体");
    private static final List<String> SKU_HINTS =
            List.of("哪个 sku", "哪个sku", "优先处理", "怎么样", "如何", "表现",
                    "怎么办", "怎么处理", "下一步", "给点建议", "该怎么");
    /**
     * 排名类问法。必须放在 SKU_STATUS 之前判断：「今天什么商品问题比较严重」
     * 没有点名商品，走单品链路只会得到全盘数字，答非所问。
     */
    private static final List<String> RANKING_HINTS =
            List.of("什么商品", "哪个商品", "哪些商品", "最严重", "最差", "问题最大",
                    "问题比较严重", "问题大", "排名", "最该", "优先处理");

    /** 差评原因里能当检索词的口碑词，命中即作为关键词过滤。 */
    private static final List<String> KEYWORDS = List.of(
            "保湿", "肤感", "质地", "香味", "气味", "包装", "价格", "物流", "客服",
            "效果", "过敏", "显色", "持久", "遮瑕", "控油", "温和", "刺激", "吸收");

    private AiIntentResolver() {
    }

    /** 预置 Q1–Q4 的固定映射，供 /api/ai/qa/ask 传给分析端口。 */
    public static Intent forQuestion(String questionId) {
        if (questionId == null) {
            return null;
        }
        return switch (questionId.trim().toUpperCase(Locale.ROOT)) {
            case "Q1" -> Intent.SKU_STATUS;
            case "Q2" -> Intent.NEGATIVE_REASON;
            case "Q3" -> Intent.ALERT_FOLLOW;
            case "Q4" -> Intent.NEGATIVE_REASON;
            default -> null;
        };
    }

    public static Resolution resolve(String text, LocalDate day, LocalDate min, LocalDate max,
                                     List<Product> products) {
        return resolve(text, day, min, max, products, null);
    }

    /**
     * @param pinned 页面（G2）已冻结的窗口，可为 null。给了就代表「范围已经定了」：
     *               问句里明确点名的日期仍然优先，但「最近 7 天」这类相对说法不再自己另算一个窗口，
     *               否则锚点前 7 天会跑出数据集，在范围校验处直接报错，连 pinned 覆盖的机会都没有。
     */
    public static Resolution resolve(String text, LocalDate day, LocalDate min, LocalDate max,
                                     List<Product> products, LocalDate[] pinned) {
        if (text == null || text.isBlank()) {
            throw new BusinessException("text 不能为空");
        }
        String t = text.trim().toLowerCase(Locale.ROOT);
        List<Product> list = products == null ? List.of() : products;

        Product matched = AiQueryParser.matchProduct(t, list);
        String keyword = firstHit(t, KEYWORDS);

        LocalDate[] asked = AiQueryParser.explicitRange(text, day);
        LocalDate[] range = asked != null ? asked
                : (pinned != null && pinned.length >= 2 && pinned[0] != null && pinned[1] != null
                        ? pinned : AiQueryParser.resolveRange(text, day));
        LocalDate start = range[0];
        LocalDate end = range[1];
        AiQueryParser.requireInRange(start, min, max);
        AiQueryParser.requireInRange(end, min, max);
        if (start.isAfter(end)) {
            throw new BusinessException("开始日期不能晚于结束日期");
        }

        Intent intent;
        if (containsAny(t, ALERT_HINTS)) {
            intent = Intent.ALERT_FOLLOW;
        } else if (matched == null && containsAny(t, RANKING_HINTS)) {
            // 点名了商品时仍按单品回答，避免「精华A 问题严重吗」被当成全盘排名
            intent = Intent.RANKING;
        } else if (containsAny(t, REASON_HINTS)) {
            intent = Intent.NEGATIVE_REASON;
        } else if (containsAny(t, TREND_HINTS)) {
            intent = Intent.TREND;
        } else if (containsAny(t, OVERVIEW_HINTS)) {
            intent = Intent.OVERVIEW;
        } else if (matched != null || containsAny(t, SKU_HINTS)) {
            intent = Intent.SKU_STATUS;
        } else {
            throw new BusinessException(AiQueryParser.UNSUPPORTED
                    + "。示例：「精华A今天怎么样」「最近差评是不是在上升」");
        }

        String skuName = matched == null ? null : matched.getTitle();
        Long productId = matched == null ? null : matched.getId();
        String category = matched == null ? AiQueryParser.categoryOf(t) : null;
        return new Resolution(intent, start, end, skuName, productId, keyword, category);
    }

    // ------------------------------------------------------------------ 内部

    private static boolean containsAny(String text, List<String> hints) {
        for (String hint : hints) {
            if (text.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    private static String firstHit(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word)) {
                return word;
            }
        }
        return null;
    }
}
