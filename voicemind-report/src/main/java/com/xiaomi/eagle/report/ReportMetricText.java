package com.xiaomi.eagle.report;

import java.util.Locale;

/**
 * 报告数值文案的唯一格式化入口。正文（headline / facts / conclusion）与 PDF 文字层都走这里，
 * 保证「同一个数字在网页上和 PDF 上长得一样」，也让兜底规则只写一遍。
 *
 * <p>规则来自真机缺陷：旧版本 3 的 PDF 文字层印着 {@code 差评率 null%}——分母是 0，
 * 比率算出来是 NaN，格式化时没兜住，一路落到 PDF。现在的口径：
 * <ul>
 *   <li><b>分母为 0</b>（口径状态 {@code N/A}）→ {@code N/A}。这是「算不出来」，不是「0%」，
 *       写 0% 会让读者以为一条差评都没有；</li>
 *   <li><b>缺值</b>（取数失败 / 索引缺失 / 上游没给）→ {@code 未知}，后面可跟状态码与原因，
 *       <b>永远不写 null / NaN / 空串</b>；</li>
 *   <li>有值 → 计数原样、比率两位小数百分比。</li>
 * </ul>
 *
 * <p>为什么不用「不可用」：口语里「不可用」既可能指分母 0 也可能指查不到，读者分不出要不要等人修；
 * {@code N/A} 与 {@code 未知} 一个是「本期确实没有可算的」，一个是「我们暂时不知道」，语义不重叠。
 */
public final class ReportMetricText {

    /** 分母为 0 / 口径不适用：确定性结论，不是缺数据。 */
    public static final String NA = "N/A";
    /** 缺值：我们不知道。可用 {@link #unknown(String, String)} 带上状态码与原因。 */
    public static final String UNKNOWN = "未知";

    private ReportMetricText() {
    }

    /** 计数文案：{@code 0}/{@code 10}；无值看状态——{@code N/A} 或 {@code 未知（状态：原因）}。 */
    public static String count(Long value, String status) {
        return count(value, status, null);
    }

    public static String count(Long value, String status, String note) {
        if (value != null) {
            return String.valueOf(value);
        }
        return missing(status, note);
    }

    /**
     * 比率文案：{@code 30.00%}；分母 0 → {@code N/A}；缺值 → {@code 未知（状态：原因）}。
     *
     * @param value  比率（百分比数值，30.0 表示 30%）；NaN/Infinity 视为缺值
     * @param status 口径状态（OK / ZERO / N/A / UNKNOWN / FAILED…）
     */
    public static String rate(Double value, String status) {
        return rate(value, status, null);
    }

    public static String rate(Double value, String status, String note) {
        if (value != null && !value.isNaN() && !value.isInfinite()) {
            return String.format(Locale.ROOT, "%.2f%%", value);
        }
        return missing(status, note);
    }

    /** 计数 + 单位；只有真数字才加「条」，「N/A / 未知」保持干净。 */
    public static String countWithUnit(Long value, String status) {
        return withUnit(count(value, status));
    }

    public static String withUnit(String text) {
        return isNumber(text) ? text + " 条" : text;
    }

    /** 差值文案（百分点）；缺值 → {@code 未知}。 */
    public static String delta(Double value, String status) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return missing(status, null);
        }
        String direction = value > 0 ? "上升" : value < 0 ? "下降" : "持平";
        return String.format(Locale.ROOT, "%s %.2f 个百分点", direction, Math.abs(value));
    }

    /**
     * 兜底清洗：任何要进正文/PDF 的字符串都过一遍。
     *
     * <p>{@code null} → {@code 未知}；字面量 {@code "null"}/{@code "NaN"}/{@code "undefined"} 同样视为缺值。
     * 这一层存在的理由是：上游 map 里 {@code put("badRate", null)} 之后，模板/渲染器拿到的是 null，
     * 谁忘了判空谁就把它印出去。
     */
    public static String sanitize(String text) {
        if (text == null) {
            return UNKNOWN;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) || "nan".equalsIgnoreCase(trimmed)
                || "undefined".equalsIgnoreCase(trimmed) || "infinity".equalsIgnoreCase(trimmed)) {
            return UNKNOWN;
        }
        return trimmed;
    }

    /** {@code OK} / {@code ZERO} 之外都算「不可直接展示数值」。 */
    public static boolean unavailable(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String code = status.trim().toUpperCase(Locale.ROOT);
        return !(code.equals("OK") || code.equals("ZERO") || code.equals("READY") || code.equals("ESTIMATED"));
    }

    static boolean isNumber(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isDigit(c) && c != ',' && c != '.') {
                return false;
            }
        }
        return true;
    }

    private static String missing(String status, String note) {
        String code = status == null || status.isBlank() ? null : status.trim();
        if (code != null && isNa(code)) {
            // 分母 0 / 口径不适用：确定性的「算不出来」，不是「不知道」
            return NA;
        }
        StringBuilder out = new StringBuilder(UNKNOWN);
        if (code != null) {
            out.append('（').append(code);
            if (note != null && !note.isBlank()) {
                out.append('：').append(note.trim());
            }
            out.append('）');
        } else if (note != null && !note.isBlank()) {
            out.append('（').append(note.trim()).append('）');
        }
        return out.toString();
    }

    private static boolean isNa(String code) {
        String upper = code.toUpperCase(Locale.ROOT);
        return upper.equals("N/A") || upper.equals("NA");
    }
}
