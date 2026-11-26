package com.xiaomi.eagle.report;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 报告叙述层：headline / 结论句只由权威指标生成，模型数字与权威值不符时改成权威值。
 *
 * <p>为什么不在提示词里要求「别写错」就够了：模型见过旧口径的数字（0 条）就会照着写，
 * 而且它还会自己拿 N÷T 算出一个差评率。提示词是约束，这里是<strong>门禁后置</strong>——
 * 把写错的数改回来，并把「改过什么」写进 payload（{@code narrativeCorrections}），
 * 读者能看出哪一句被权威值纠正过，而不是以为模型原样写对了。
 *
 * <p>纠正范围刻意收窄：
 * <ul>
 *   <li>{@code 差评率 X%} → 权威差评率（比率唯一来源）；</li>
 *   <li>{@code 本期/当日 评论 N 条}、{@code 本期/当日 负面 N 条} → 权威计数（带窗口词才改，
 *       避免把「包装破损负面 12 条」这种标签明细改掉）；</li>
 *   <li>{@code 上升/下降 X 个百分点} → 权威两期差值。</li>
 * </ul>
 *
 * <p>口径不可用时（N/A / UNKNOWN / FAILED）叙述里写「不可用（状态）」，
 * 绝不写成 0 —— 这正是真机上「差评率为 无」那句话的成因。
 */
@Slf4j
@Service
public class ReportNarrativeService {

    private static final Pattern RATE = Pattern.compile("差评率\\s*[:：]?\\s*(\\d+(?:\\.\\d+)?)\\s*%");
    private static final Pattern CURRENT_TOTAL = Pattern.compile("(?:本期|当日|当周|本周|本报告期)\\s*(?:评论|评论数)\\s*"
            + "(\\d[\\d,]*)\\s*条");
    /**
     * 负面条数：允许「，负面 12 条」这种省略窗口词的写法，但要求前面是句读，
     * 避免把「包装破损 负面 12 条」这类标签明细改成全盘数。
     */
    private static final Pattern CURRENT_BAD = Pattern.compile("(?:^|[，。；、])\\s*(?:本期|当日|当周|本周|本报告期)?\\s*"
            + "(?:负面|差评)\\s*(\\d[\\d,]*)\\s*条");
    private static final Pattern DELTA = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*个百分点");

    /** 一句话口径：headline / factsSentence / conclusion 三者都从这里出，数字只有一份来源。 */
    public record Facts(String headline, String factsSentence, String conclusion, Double badRate,
                        Long total, Long bad, Double delta, String totalText, String badText,
                        String rateText, String deltaText) {
    }

    /** 一条纠正记录：字段 + 原文 + 权威值 + 原因，写进 payload 供审计。 */
    public record Correction(String field, String from, String to, String reason) {

        public Map<String, Object> view() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("field", field);
            map.put("from", from);
            map.put("to", to);
            map.put("reason", reason);
            return map;
        }
    }

    public record Corrected(ReportModels.ReportAnalysis analysis, List<Correction> corrections) {

        public Corrected {
            corrections = corrections == null ? List.of() : List.copyOf(corrections);
        }

        public boolean corrected() {
            return !corrections.isEmpty();
        }
    }

    // ------------------------------------------------------------------ 权威事实

    /** 从冻结快照里取权威事实（口径已由取数层决定，这里只负责读）。 */
    public Facts factsOf(Map<String, Object> snapshot) {
        Map<String, Object> scope = map(snapshot.get("scope"));
        String who = whoOf(scope);
        Map<String, Object> range = map(snapshot.get("range"));
        String period = period(range, snapshot.get("bizDate"));
        return facts(who, period, map(snapshot.get("metrics")), map(snapshot.get("metricStatus")),
                map(snapshot.get("metricNotes")), map(snapshot.get("comparison")));
    }

    /**
     * 范围的名字：单品写「SKU 7002」，只有全盘才写「全盘」。
     *
     * <p>以前这里只看 {@code scope.sku} 有没有值，快照里没写 scope 就一律「全盘」——
     * 于是 SKU 7002 的日报标题写着「全盘 …」，同一份报告正文和详情各说各的。
     * 现在优先用快照里已经算好的 {@code label}（与 PDF 标题同一个来源），再退回 sku / 全盘。
     */
    public static String whoOf(Map<String, Object> scope) {
        Object label = scope == null ? null : scope.get("label");
        if (label != null && !String.valueOf(label).isBlank()) {
            return String.valueOf(label);
        }
        Object sku = scope == null ? null : scope.get("sku");
        if (sku != null && !String.valueOf(sku).isBlank()) {
            return "SKU " + sku;
        }
        return "全盘";
    }

    public Facts facts(String who, String period, Map<String, Object> metrics,
                       Map<String, Object> status, Map<String, Object> notes,
                       Map<String, Object> comparison) {
        Long total = number(metrics.get("totalComments"));
        Long bad = number(metrics.get("badCount"));
        Double rate = decimal(metrics.get("badRate"));
        Map<String, Object> previous = map(comparison.get("previous"));
        Double delta = decimal(comparison.get("badRateDelta"));

        // 数值文案统一从 ReportMetricText 出：分母 0 → N/A，缺值 → 未知，绝不出现 null/NaN
        String totalText = ReportMetricText.withUnit(
                ReportMetricText.count(total, state(status, "totalComments"), note(notes, "T")));
        String badText = ReportMetricText.withUnit(
                ReportMetricText.count(bad, state(status, "badCount"), note(notes, "N")));
        String rateText = ReportMetricText.rate(rate, state(status, "badRate"), note(notes, "N/T"));
        String deltaText = ReportMetricText.delta(delta, state(status, "badRateDelta"));

        StringBuilder sentence = new StringBuilder();
        sentence.append("本期评论 ").append(totalText).append("，负面 ").append(badText)
                .append("，差评率 ").append(rateText).append("。");
        String headline = who + " " + period + " 评论 " + totalText + "，负面 " + badText
                + "，差评率 " + rateText;
        StringBuilder conclusion = new StringBuilder();
        conclusion.append("本期差评率 ").append(rateText);
        if (Boolean.TRUE.equals(comparison.get("available")) && delta != null) {
            conclusion.append("，较对比期 ").append(deltaText)
                    .append("（对比期差评率 ").append(rateText(previous.get("badRate"))).append("）");
        } else if (Boolean.TRUE.equals(comparison.get("available"))) {
            conclusion.append("，对比期不可比（差评率 ")
                    .append(rateText(previous.get("badRate"))).append("）");
        } else {
            conclusion.append("，没有可比对比期");
        }
        conclusion.append("。");
        return new Facts(headline, sentence.toString(), conclusion.toString(), rate, total, bad, delta,
                totalText, badText, rateText, deltaText);
    }

    // ------------------------------------------------------------------ 纠正

    /**
     * 用权威值纠正模型叙述：只改「写错的数字」，不重写观点。
     *
     * @return 纠正后的分析 + 纠正明细（为空表示模型数字与权威值一致）
     */
    public Corrected correct(ReportModels.ReportAnalysis analysis, Facts facts) {
        if (analysis == null || facts == null) {
            return new Corrected(analysis, List.of());
        }
        List<Correction> corrections = new ArrayList<>();
        String summary = rewrite(text(analysis.summary()), facts, "summary", corrections);
        String trend = rewrite(text(analysis.trend()), facts, "trend", corrections);
        // 首句必须是权威事实句：模型没写（或写了别的窗口）就补在最前面，而不是让它自由发挥
        if (!summary.contains(facts.factsSentence())) {
            String merged = facts.factsSentence() + summary;
            corrections.add(new Correction("summary", shorten(summary), facts.factsSentence(),
                    "FACTS_SENTENCE_PREFIXED"));
            summary = merged;
        }
        ReportModels.ReportAnalysis corrected = new ReportModels.ReportAnalysis(summary, trend,
                analysis.risks(), analysis.evidenceIds(), analysis.suggestions());
        if (!corrections.isEmpty()) {
            log.info("report narrative corrected {} placeholders: {}", corrections.size(), corrections);
        }
        return new Corrected(corrected, corrections);
    }

    private String rewrite(String prose, Facts facts, String field, List<Correction> corrections) {
        if (prose == null || prose.isBlank()) {
            return prose;
        }
        String text = prose;
        if (facts.badRate() != null) {
            text = replaceAll(text, RATE, field, corrections, "RATE_CORRECTED", matcher -> {
                double value = Double.parseDouble(matcher.group(1));
                if (Math.abs(value - facts.badRate()) <= 0.01d) {
                    return null;
                }
                return String.format(Locale.ROOT, "差评率 %.2f%%", facts.badRate());
            });
        } else {
            text = replaceAll(text, RATE, field, corrections, "RATE_UNAVAILABLE", matcher ->
                    "差评率 " + facts.rateText());
        }
        if (facts.total() != null) {
            text = replaceAll(text, CURRENT_TOTAL, field, corrections, "TOTAL_CORRECTED", matcher -> {
                long value = Long.parseLong(matcher.group(1).replace(",", ""));
                return value == facts.total() ? null
                        : matcher.group(0).replace(matcher.group(1), String.valueOf(facts.total()));
            });
        } else {
            // 条数不可用时，模型写的「本期评论 0 条」必须换成状态，否则读者以为真的没有评论
            text = replaceAll(text, CURRENT_TOTAL, field, corrections, "TOTAL_UNAVAILABLE", matcher ->
                    matcher.group(0).replace(matcher.group(1) + " 条", facts.totalText()));
        }
        if (facts.bad() != null) {
            text = replaceAll(text, CURRENT_BAD, field, corrections, "BAD_CORRECTED", matcher -> {
                long value = Long.parseLong(matcher.group(1).replace(",", ""));
                return value == facts.bad() ? null
                        : matcher.group(0).replace(matcher.group(1), String.valueOf(facts.bad()));
            });
        } else {
            text = replaceAll(text, CURRENT_BAD, field, corrections, "BAD_UNAVAILABLE", matcher ->
                    matcher.group(0).replace(matcher.group(1) + " 条", facts.badText()));
        }
        if (facts.delta() != null) {
            text = replaceAll(text, DELTA, field, corrections, "DELTA_CORRECTED", matcher -> {
                double value = Double.parseDouble(matcher.group(1));
                if (Math.abs(value - Math.abs(facts.delta())) <= 0.01d) {
                    return null;
                }
                return String.format(Locale.ROOT, "%.2f 个百分点", Math.abs(facts.delta()));
            });
        }
        return text;
    }

    private interface Replacement {
        /** 返回 null 表示这个匹配是正确的，不改。 */
        String replace(Matcher matcher);
    }

    private String replaceAll(String text, Pattern pattern, String field, List<Correction> corrections,
                              String reason, Replacement replacement) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String next = replacement.replace(matcher);
            if (next == null) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            corrections.add(new Correction(field, matcher.group(0), next, reason));
            matcher.appendReplacement(out, Matcher.quoteReplacement(next));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    // ------------------------------------------------------------------ 小工具

    private String period(Map<String, Object> range, Object bizDate) {
        Object start = range.get("start");
        Object end = range.get("end");
        if (start != null && end != null && !String.valueOf(start).equals(String.valueOf(end))) {
            return start + "~" + end;
        }
        return bizDate == null ? "" : String.valueOf(bizDate).trim();
    }

    private String state(Map<String, Object> status, String key) {
        Object value = status.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private String note(Map<String, Object> notes, String key) {
        Object value = notes.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private String rateText(Object value) {
        return ReportMetricText.rate(decimal(value), null);
    }

    private Long number(Object value) {
        Double decimal = decimal(value);
        return decimal == null ? null : Math.round(decimal);
    }

    private Double decimal(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof CharSequence text) {
            String trimmed = text.toString().trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            try {
                return Double.parseDouble(trimmed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private String text(String value) {
        return value == null ? "" : value;
    }

    private String shorten(String value) {
        return value == null || value.length() <= 60 ? value : value.substring(0, 60) + "…";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
