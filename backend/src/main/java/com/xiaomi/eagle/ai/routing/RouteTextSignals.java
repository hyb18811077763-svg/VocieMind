package com.xiaomi.eagle.ai.routing;

import com.xiaomi.eagle.ai.routing.RouteModels.ProductRef;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用户原话里的「硬信号」：日期、商品、品类、明显越界语义。
 *
 * <p>存在的意义：模型可能把「精华A」读成「粉底液B」、把「和上周比」当成普通单窗口查询。
 * 这些信号在 Java 侧独立解析，作为校验模型的权威依据——模型可以补充，但不能替换。
 * 这里只做确定性的字面匹配，不做任何"理解"，理解由路由模型负责。
 */
public final class RouteTextSignals {

    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final List<String> COMPARISON_WORDS = List.of("对比", "比较", "相比", "VS", "vs", "哪个更");
    private static final List<String> ACTION_WORDS =
            List.of("下架", "退款", "退货", "发邮件", "发短信", "打电话", "改价", "调价", "删除评论", "封号");
    private static final List<String> NEGATIONS = List.of("不要", "不用", "别", "无需", "不需要");

    private RouteTextSignals() {
    }

    /** 原话里出现的 ISO 日期（去重、升序）；两个以上时由校验器判为歧义。 */
    public static List<LocalDate> isoDates(String text) {
        Set<LocalDate> dates = new LinkedHashSet<>();
        if (text == null) {
            return List.of();
        }
        Matcher m = ISO_DATE.matcher(text);
        while (m.find()) {
            try {
                dates.add(LocalDate.of(Integer.parseInt(m.group(1)),
                        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))));
            } catch (RuntimeException ignored) {
                // 非法日期（如 2026-13-40）不当作信号，按"没写日期"处理
            }
        }
        List<LocalDate> out = new ArrayList<>(dates);
        out.sort(LocalDate::compareTo);
        return List.copyOf(out);
    }

    /** 相对日期信号；多个信号同时出现（如"昨天和最近7天"）返回空，交给校验器追问。 */
    public static String relativeDateHint(String text) {
        if (text == null) {
            return null;
        }
        Set<String> hits = new LinkedHashSet<>();
        if (text.contains("今天") || text.contains("今日")) {
            hits.add("TODAY");
        }
        if (text.contains("昨天") || text.contains("昨日")) {
            hits.add("YESTERDAY");
        }
        if (text.contains("最近7天") || text.contains("近7天") || text.contains("最近七天")
                || text.contains("近一周") || text.contains("最近一周")) {
            hits.add("LAST_7_DAYS");
        }
        if (text.contains("本周") || text.contains("这周") || text.contains("本星期")) {
            hits.add("THIS_WEEK");
        }
        return hits.size() == 1 ? hits.iterator().next() : null;
    }

    /**
     * 原话里同时出现两个以上**不同**相对日期时才判歧义。
     * 注意"最近7天"本身包含"近7天"，按关键词个数直接计数会把一句话误判成两个时间。
     */
    public static boolean ambiguousRelativeDate(String text) {
        if (text == null) {
            return false;
        }
        Set<String> hits = new LinkedHashSet<>();
        if (text.contains("今天") || text.contains("今日")) {
            hits.add("TODAY");
        }
        if (text.contains("昨天") || text.contains("昨日")) {
            hits.add("YESTERDAY");
        }
        if (text.contains("最近7天") || text.contains("近7天") || text.contains("最近七天")
                || text.contains("近一周") || text.contains("最近一周")) {
            hits.add("LAST_7_DAYS");
        }
        if (text.contains("本周") || text.contains("这周") || text.contains("本星期")) {
            hits.add("THIS_WEEK");
        }
        return hits.size() > 1;
    }

    /** 比较语义：首版不支持双对象/跨窗口比较，必须明确拒绝而不是只答一半。 */
    public static boolean comparison(String text) {
        if (text == null) {
            return false;
        }
        for (String word : COMPARISON_WORDS) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 业务执行类动词：只提供建议，不能假装已经执行。 */
    public static boolean businessAction(String text) {
        if (text == null) {
            return false;
        }
        for (String word : ACTION_WORDS) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按目录匹配商品：先长别名、再去掉"演示/护肤"前缀的简称。
     * 返回所有命中的不同商品，由调用方决定多命中即拒绝，不取最长命中了事。
     */
    public static List<ProductRef> matchedProducts(String text, List<ProductRef> products) {
        if (text == null || products == null || products.isEmpty()) {
            return List.of();
        }
        String haystack = text.replace(" ", "");
        List<ProductRef> hits = new ArrayList<>();
        for (ProductRef product : products) {
            if (hits.contains(product)) {
                continue;
            }
            Set<String> names = new LinkedHashSet<>();
            if (product.skuName() != null) {
                names.add(product.skuName());
            }
            names.addAll(product.aliases());
            for (String name : names) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                String normalized = name.replace(" ", "");
                String shortName = normalized.replace("演示", "").replace("护肤", "");
                if (haystack.contains(normalized) || (!shortName.isBlank() && haystack.contains(shortName))) {
                    hits.add(product);
                    break;
                }
            }
        }
        return List.copyOf(hits);
    }

    /** 品类匹配：只接受目录里给出的品类名（可含"护肤精华/精华"这类常用简写）。 */
    public static String matchedCategory(String text, List<String> categories) {
        if (text == null || categories == null) {
            return null;
        }
        String haystack = text.replace(" ", "");
        String hit = null;
        for (String category : categories) {
            if (category == null) {
                continue;
            }
            String name = category.replace(" ", "");
            String shortName = name.replace("护肤", "");
            if (haystack.contains(name) || (!shortName.isBlank() && haystack.contains(shortName))) {
                // 多个品类同时出现说明在对比，交给比较语义拒绝；这里只记第一个，调用方另行判多命中。
                if (hit != null && !hit.equals(category)) {
                    return "__MULTI__";
                }
                hit = category;
            }
        }
        return hit;
    }

    /** "取消/重新开始"表示丢弃上一轮待补充需求，不当成新的分析问题。 */
    public static boolean cancelPending(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim();
        return List.of("取消", "算了", "不用了", "重新开始", "清空", "重来").contains(trimmed);
    }

    /** 简单的否定保护：别说"不要下架"就被当成越界动作。 */
    public static boolean negated(String text) {
        if (text == null) {
            return false;
        }
        for (String word : NEGATIONS) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }
}
