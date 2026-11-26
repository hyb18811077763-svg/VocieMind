package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.Product;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自然语言 / 工具参数里的日期、商品、品类解析。
 *
 * <p>为什么单独抽出来：规则意图链路（{@link AiIntentResolver}）和工具接口
 * （{@code /api/ai/tools/*}）必须给出同一套窗口与商品口径，否则同一个问题
 * 走不同链路会得到两个日期、两个商品。这里只做解析与校验，不取数。
 */
public final class AiQueryParser {

    /** 识别不了时的统一文案：规则回退与拒答引导共用同一句。 */
    public static final String UNSUPPORTED =
            "目前只支持查看总览、某一商品、趋势变化、差评原因、预警跟进";
    /** 拒答时前端直接展示、并原样作为下一次提问的三条引导。 */
    public static final List<String> SUGGESTED_QUESTIONS = List.of(
            "今天什么商品问题比较严重",
            "最近整体评论表现怎么样",
            "最近差评在抱怨什么");

    /** 品类词：命中但没有具体商品时，按品类过滤，不硬猜是 A 还是 B。 */
    public static final List<String[]> CATEGORIES = List.of(
            new String[]{"护肤", "护肤精华"},
            new String[]{"精华", "护肤精华"},
            new String[]{"粉底", "粉底液"},
            new String[]{"口红", "口红"});

    public static final List<String> CATEGORY_NAMES = List.of("护肤精华", "粉底液", "口红");

    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final Pattern SHORT_DATE = Pattern.compile("(\\d{1,2})\\s*[月/-]\\s*(\\d{1,2})\\s*日?");
    private static final List<String> WEEK_WORDS = List.of("这一周", "本周", "最近", "近7", "近 7", "week");

    private AiQueryParser() {
    }

    // ------------------------------------------------------------------ 日期

    /** 文本里的窗口：绝对日期 > 今天 / 昨天 > 本周（当天往前 6 天）> 当天。 */
    public static LocalDate[] resolveRange(String text, LocalDate day) {
        String raw = text == null ? "" : text.trim();
        String lower = raw.toLowerCase(Locale.ROOT);
        Matcher iso = ISO_DATE.matcher(raw);
        if (iso.find()) {
            LocalDate parsed = LocalDate.of(Integer.parseInt(iso.group(1)),
                    Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            return new LocalDate[]{parsed, parsed};
        }
        Matcher shortDate = SHORT_DATE.matcher(raw);
        if (shortDate.find()) {
            int month = Integer.parseInt(shortDate.group(1));
            int dayOfMonth = Integer.parseInt(shortDate.group(2));
            if (month >= 1 && month <= 12 && dayOfMonth >= 1 && dayOfMonth <= 31) {
                LocalDate parsed = LocalDate.of(day.getYear(), month, dayOfMonth);
                return new LocalDate[]{parsed, parsed};
            }
        }
        if (lower.contains("yesterday") || raw.contains("昨天")) {
            LocalDate yesterday = day.minusDays(1);
            return new LocalDate[]{yesterday, yesterday};
        }
        if (lower.contains("today") || raw.contains("今天")) {
            return new LocalDate[]{day, day};
        }
        for (String word : WEEK_WORDS) {
            if (lower.contains(word)) {
                return new LocalDate[]{day.minusDays(6), day};
            }
        }
        return new LocalDate[]{day, day};
    }

    /**
     * 工具参数里的窗口。模型可能给 date，也可能给 startDate + endDate，
     * 也可能什么都不给（那就按当天）；全部按数据集区间校验，不让模型造日期。
     */
    public static LocalDate[] toolRange(Map<String, Object> args, LocalDate day,
                                        LocalDate min, LocalDate max) {
        Map<String, Object> a = args == null ? Map.of() : args;
        LocalDate start = parseDay(a.get("startDate"), day);
        LocalDate end = parseDay(a.get("endDate"), day);
        LocalDate single = parseDay(a.get("date"), day);
        if (start == null && end == null && single == null) {
            start = day;
            end = day;
        } else if (start == null && end == null) {
            start = single;
            end = single;
        } else {
            start = start == null ? end : start;
            end = end == null ? start : end;
        }
        requireInRange(start, min, max);
        requireInRange(end, min, max);
        if (start.isAfter(end)) {
            throw new BusinessException("开始日期不能晚于结束日期");
        }
        return new LocalDate[]{start, end};
    }

    /** 单个日期参数：ISO、M-D，或「今天 / 昨天」这类相对说法。 */
    public static LocalDate parseDay(Object value, LocalDate day) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) {
            return null;
        }
        Matcher iso = ISO_DATE.matcher(text);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)),
                        Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            } catch (RuntimeException e) {
                throw new BusinessException("日期格式不正确：「" + text + "」");
            }
        }
        if (text.contains("今天") || "today".equalsIgnoreCase(text)) {
            return day;
        }
        if (text.contains("昨天") || "yesterday".equalsIgnoreCase(text)) {
            return day.minusDays(1);
        }
        Matcher shortDate = SHORT_DATE.matcher(text);
        if (shortDate.find()) {
            int month = Integer.parseInt(shortDate.group(1));
            int dayOfMonth = Integer.parseInt(shortDate.group(2));
            if (month >= 1 && month <= 12 && dayOfMonth >= 1 && dayOfMonth <= 31) {
                return LocalDate.of(day.getYear(), month, dayOfMonth);
            }
        }
        throw new BusinessException("日期格式不正确：「" + text + "」，请用 2026-11-12");
    }

    /**
     * 问句里**明确**写了哪一天/哪两天时才返回，否则 null。
     *
     * <p>与 {@link #resolveRange} 的区别：这里不把「最近/本周/今天」这类相对说法算成窗口。
     * 用途是「页面已经冻结了范围」时决定谁优先：问句里点名某天要以问句为准，
     * 相对说法则让位给页面锁定的窗口（否则「最近」被解释成锚点前 7 天，
     * 而锚点只是窗末日，就会出现 11-04 被算成 10-29~11-04、越出数据集直接报错）。
     */
    public static LocalDate[] explicitRange(String text, LocalDate day) {
        String raw = text == null ? "" : text.trim();
        String lower = raw.toLowerCase(Locale.ROOT);
        Matcher iso = ISO_DATE.matcher(raw);
        if (iso.find()) {
            LocalDate parsed = LocalDate.of(Integer.parseInt(iso.group(1)),
                    Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            return new LocalDate[]{parsed, parsed};
        }
        Matcher shortDate = SHORT_DATE.matcher(raw);
        if (shortDate.find()) {
            int month = Integer.parseInt(shortDate.group(1));
            int dayOfMonth = Integer.parseInt(shortDate.group(2));
            if (month >= 1 && month <= 12 && dayOfMonth >= 1 && dayOfMonth <= 31) {
                LocalDate parsed = LocalDate.of(day.getYear(), month, dayOfMonth);
                return new LocalDate[]{parsed, parsed};
            }
        }
        if (lower.contains("yesterday") || raw.contains("昨天")) {
            LocalDate yesterday = day.minusDays(1);
            return new LocalDate[]{yesterday, yesterday};
        }
        if (lower.contains("today") || raw.contains("今天")) {
            return new LocalDate[]{day, day};
        }
        return null;
    }

    public static void requireInRange(LocalDate date, LocalDate min, LocalDate max) {
        if (date == null) {
            throw new BusinessException("日期不能为空");
        }
        if ((min != null && date.isBefore(min)) || (max != null && date.isAfter(max))) {
            throw new BusinessException("日期 " + date + " 超出数据集区间 "
                    + (min == null ? "?" : min) + " ~ " + (max == null ? "?" : max)
                    + "，不能编造该日期的数据");
        }
    }

    // ------------------------------------------------------------------ 商品 / 品类

    /**
     * 商品别名：中文全名、去掉「演示」、再去掉「护肤」（得到「精华A」）、sku、externalSkuId。
     * 命中多个时取最长别名，避免「精华A」被「精华」类词误抢。
     */
    public static Set<String> aliases(Product product) {
        Set<String> out = new LinkedHashSet<>();
        if (product == null) {
            return out;
        }
        String title = product.getTitle();
        if (title != null) {
            out.add(title);
            out.add(title.replace("演示", ""));
            out.add(title.replace("演示", "").replace("护肤", ""));
        }
        if (product.getSku() != null) {
            out.add(product.getSku());
        }
        if (product.getExternalSkuId() != null) {
            out.add(product.getExternalSkuId());
        }
        return out;
    }

    /** 文本里最长的商品别名命中；没命中返回 null（由调用方决定是否继续按品类）。 */
    public static Product matchProduct(String text, List<Product> products) {
        if (text == null || products == null) {
            return null;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        Product best = null;
        int bestLength = 0;
        for (Product product : products) {
            for (String alias : aliases(product)) {
                String candidate = alias.toLowerCase(Locale.ROOT);
                if (!candidate.isEmpty() && candidate.length() > bestLength && lower.contains(candidate)) {
                    best = product;
                    bestLength = candidate.length();
                }
            }
        }
        return best;
    }

    /** 工具参数里的 sku 必须能解析到现存商品，否则直接 400，不猜。 */
    public static Product requireProduct(String value, List<Product> products) {
        if (value == null || value.isBlank()) {
            throw new BusinessException("sku 不能为空");
        }
        Product matched = matchProduct(value, products);
        if (matched == null) {
            throw new BusinessException("未找到商品「" + value.trim() + "」");
        }
        return matched;
    }

    /** 只说了品类没点名商品时的兜底；返回官方品类名，识别不了返回 null。 */
    public static String categoryOf(String text) {
        if (text == null) {
            return null;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String[] entry : CATEGORIES) {
            if (lower.contains(entry[0])) {
                return entry[1];
            }
        }
        return null;
    }

    /** 兼容旧演示调用方；在线工具应传当前基础配置中的品类。 */
    public static String requireCategory(Object value) {
        return requireCategory(value, CATEGORY_NAMES);
    }

    /** 按当前目录校验品类；未知品类必须拒绝，防止误查全部商品。 */
    public static String requireCategory(Object value, List<String> allowedCategories) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) return null;
        List<String> allowed = allowedCategories == null ? List.of() : allowedCategories;
        // ① 真实目录精确命中优先；② 旧别名只有在当前目录存在时才能使用。
        if (allowed.contains(text)) return text;
        String byWord = categoryOf(text);
        if (byWord != null && allowed.contains(byWord)) return byWord;
        // ③ 缺失品类不能置空后继续查，否则数码问题会拿全品类指标回答。
        throw new BusinessException("未找到品类「" + text + "」，可选品类：" + String.join("、", allowed));
    }
}
