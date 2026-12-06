package com.xiaomi.eagle.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 四类校验：结构、数字、证据、结论。
 *
 * <p>不重算业务指标，只核对「模型写的」和「快照里的」是否一致——
 * 一旦模型把差评率写错、把方向说反、引用了快照外的评论，这篇报告就不能算完整版，
 * 只能降级成 BASIC（基础数据）或直接失败。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReportValidationService {

    private static final Pattern PERCENT = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*%");
    private static final Pattern COUNT = Pattern.compile("(\\d{1,7})\\s*(条|款|次|家)");
    private static final double DEFAULT_RATE_TOLERANCE = 0.6d;
    private static final double DEFAULT_DELTA_FLAT = 0.2d;

    /** 窗口提示词：只有明确说「本期」的句子才能用本期比率，说「对比期」的只能用对比期比率。 */
    private static final List<String> CURRENT_HINTS = List.of("本期", "本报告期", "当前", "当日", "当周", "本周", "今天");
    private static final List<String> PREVIOUS_HINTS = List.of("对比期", "上期", "环比", "较上期", "较前", "上一期", "前一日", "上一周");

    private static final List<String> UP = List.of("上升", "走高", "上涨", "增加", "恶化", "升高", "增长");
    private static final List<String> DOWN = List.of("下降", "回落", "下跌", "减少", "改善", "降低", "好转");
    private static final List<String> FLAT = List.of("持平", "基本持平", "持平略", "无明显变化");
    private static final List<String> STRONG = List.of("显著", "明显", "大幅", "急剧", "恶化");

    private final ReportProperties properties;

    public ReportModels.ValidationResult validate(ReportModels.ReportAnalysis analysis,
                                                  Map<String, Object> snapshot) {
        return validate(analysis, snapshot, null);
    }

    /**
     * @param config 本轮冻结配置；阈值（容差/持平区间/样本下限）从这里取，
     *               保证「这一轮用哪套口径」和提示词是同一份冻结版本。
     */
    @SuppressWarnings("unchecked")
    public ReportModels.ValidationResult validate(ReportModels.ReportAnalysis analysis,
                                                  Map<String, Object> snapshot, ReportConfig config) {
        double tolerance = config == null ? DEFAULT_RATE_TOLERANCE : config.rateTolerance();
        double deltaFlat = config == null ? DEFAULT_DELTA_FLAT : config.deltaFlat();
        int minSample = config == null ? properties.getMinSample() : config.minSample();
        List<String> errors = new ArrayList<>();
        Map<String, Object> checks = new LinkedHashMap<>();

        Map<String, Object> metrics = map(snapshot.get("metrics"));
        Map<String, Object> comparison = map(snapshot.get("comparison"));
        Map<String, Object> range = map(snapshot.get("range"));
        List<Map<String, Object>> tags = rows(snapshot.get("tags"));
        List<Map<String, Object>> evidence = rows(snapshot.get("evidence"));

        // ① 结构
        List<String> structure = new ArrayList<>();
        if (analysis == null) {
            structure.add("MISSING_ANALYSIS");
        } else {
            if (blank(analysis.summary())) {
                structure.add("EMPTY_SUMMARY");
            }
            if (blank(analysis.trend())) {
                structure.add("EMPTY_TREND");
            }
            if (analysis.suggestions() == null || analysis.suggestions().isEmpty()) {
                structure.add("EMPTY_SUGGESTIONS");
            }
            for (ReportModels.Risk risk : analysis.risks() == null ? List.<ReportModels.Risk>of() : analysis.risks()) {
                if (!Set.of("high", "medium", "low").contains(risk.severity())) {
                    structure.add("BAD_SEVERITY:" + risk.severity());
                }
                if (blank(risk.title()) || blank(risk.detail())) {
                    structure.add("EMPTY_RISK_FIELD");
                }
            }
        }
        checks.put("structure", structure.isEmpty());
        errors.addAll(structure);
        if (analysis == null) {
            checks.put("numbers", false);
            checks.put("evidence", false);
            checks.put("conclusion", false);
            return ReportModels.ValidationResult.failed(errors, checks);
        }

        // ② 数字：比率必须落在快照的某个比率附近；带单位的计数必须是快照里的数
        Set<Double> rates = rates(metrics, comparison, tags, snapshot);
        Set<Long> counts = counts(metrics, comparison, tags, evidence, range, snapshot);
        // 快照里任何位置出现过的数都算「有据可查」：趋势点、商品行、预警阈值也一样要能用，
        // 只按 metrics/tags 建白名单会把模型正确引用商品差评率判成编造。
        collectNumbers(snapshot, rates, counts);
        String prose = String.join("\n", analysis.summary(), analysis.trend(),
                String.join("\n", analysis.suggestions()),
                analysis.risks().stream().map(r -> r.title() + " " + r.detail()).reduce("", (a, b) -> a + "\n" + b));
        List<String> numberErrors = new ArrayList<>();
        Matcher percents = PERCENT.matcher(prose);
        while (percents.find()) {
            double value = Double.parseDouble(percents.group(1));
            if (!nearAny(value, rates, tolerance)) {
                numberErrors.add("RATE_MISMATCH:" + percents.group(1) + "%");
            }
        }
        numberErrors.addAll(windowSwaps(prose, snapshot, metrics, comparison, tags, tolerance));
        Matcher countMatcher = COUNT.matcher(prose);
        while (countMatcher.find()) {
            long value = Long.parseLong(countMatcher.group(1));
            if (!counts.contains(value)) {
                numberErrors.add("COUNT_MISMATCH:" + value + countMatcher.group(2));
            }
        }
        checks.put("numbers", numberErrors.isEmpty());
        checks.put("allowedRates", rates.size());
        checks.put("allowedCounts", counts.size());
        errors.addAll(numberErrors);

        // ③ 证据：只能引用快照里的评论
        Set<Long> allowed = new LinkedHashSet<>();
        for (Map<String, Object> row : evidence) {
            Double id = decimal(row.get("id"));
            if (id != null) {
                allowed.add(Math.round(id));
            }
        }
        List<String> evidenceErrors = new ArrayList<>();
        Map<Long, String> evidenceDates = new LinkedHashMap<>();
        for (Map<String, Object> row : evidence) {
            Double id = decimal(row.get("id"));
            if (id != null && row.get("commentDate") != null) {
                evidenceDates.put(Math.round(id), String.valueOf(row.get("commentDate")));
            }
        }
        String windowStart = range.get("start") == null ? null : String.valueOf(range.get("start"));
        String windowEnd = range.get("end") == null ? null : String.valueOf(range.get("end"));
        for (Long id : analysis.evidenceIds() == null ? List.<Long>of() : analysis.evidenceIds()) {
            if (!allowed.contains(id)) {
                evidenceErrors.add("EVIDENCE_OUT_OF_SNAPSHOT:" + id);
                continue;
            }
            String date = evidenceDates.get(id);
            if (date != null && windowStart != null && windowEnd != null
                    && (date.compareTo(windowStart) < 0 || date.compareTo(windowEnd) > 0)) {
                // 在快照里但不在本期窗口：说明它来自趋势/对比期，不能当本期论据
                evidenceErrors.add("EVIDENCE_OUT_OF_RANGE:" + id + "@" + date);
            }
        }
        if (!analysis.risks().isEmpty() && (analysis.evidenceIds() == null || analysis.evidenceIds().isEmpty())) {
            evidenceErrors.add("RISK_WITHOUT_EVIDENCE");
        }
        checks.put("evidence", evidenceErrors.isEmpty());
        errors.addAll(evidenceErrors);

        // ④ 结论：趋势方向与两期差值一致，样本不足不得下强判断
        List<String> conclusionErrors = new ArrayList<>();
        Double delta = decimal(comparison.get("badRateDelta"));
        boolean previousAvailable = Boolean.TRUE.equals(comparison.get("available"));
        if (!previousAvailable && containsAny(analysis.trend(), List.of("比上期", "与上期", "较上期", "环比", "较前"))) {
            conclusionErrors.add("COMPARISON_UNAVAILABLE");
        }
        if (previousAvailable && delta != null) {
            boolean up = containsAny(analysis.trend(), UP);
            boolean down = containsAny(analysis.trend(), DOWN);
            boolean flat = containsAny(analysis.trend(), FLAT);
            if (Math.abs(delta) <= deltaFlat && (up || down) && !flat) {
                conclusionErrors.add("DIRECTION_FLAT_BUT_ASSERTED:" + delta);
            }
            if (delta > deltaFlat && down && !up) {
                conclusionErrors.add("DIRECTION_OPPOSITE:" + delta);
            }
            if (delta < -deltaFlat && up && !down) {
                conclusionErrors.add("DIRECTION_OPPOSITE:" + delta);
            }
        }
        Double total = decimal(metrics.get("totalComments"));
        long sample = total == null ? 0L : Math.round(total);
        if (sample < minSample && containsAny(prose, STRONG)) {
            conclusionErrors.add("SAMPLE_TOO_SMALL:" + sample);
        }
        checks.put("conclusion", conclusionErrors.isEmpty());
        errors.addAll(conclusionErrors);

        return new ReportModels.ValidationResult(errors.isEmpty(), errors, checks);
    }

    private Set<Double> rates(Map<String, Object> metrics, Map<String, Object> comparison,
                              List<Map<String, Object>> tags, Map<String, Object> snapshot) {
        Set<Double> rates = new LinkedHashSet<>();
        addRate(rates, metrics.get("badRate"));
        addRate(rates, metrics.get("goodRate"));
        addRate(rates, metrics.get("psi"));
        Map<String, Object> previous = map(comparison.get("previous"));
        addRate(rates, previous.get("badRate"));
        addRate(rates, previous.get("goodRate"));
        addRate(rates, comparison.get("badRateDelta"));
        for (Map<String, Object> tag : tags) {
            addRate(rates, tag.get("sharePct"));
            addRate(rates, tag.get("tagBadRate"));
        }
        for (Map<String, Object> sku : rows(snapshot.get("skus"))) {
            addRate(rates, sku.get("badRate"));
        }
        return rates;
    }

    /**
     * 两期比率互换：句子说「本期」却用了只在对比期出现的值（或反之）。
     *
     * <p>这是「数字都在快照里」也拦不住的一类错误——模型把 22.22% 和 27.22% 写反，
     * 每个数都能在快照里找到，但结论完全相反。
     */
    private List<String> windowSwaps(String prose, Map<String, Object> snapshot,
                                     Map<String, Object> metrics, Map<String, Object> comparison,
                                     List<Map<String, Object>> tags, double tolerance) {
        Set<Double> current = new LinkedHashSet<>();
        addRate(current, metrics.get("badRate"));
        addRate(current, metrics.get("goodRate"));
        addRate(current, metrics.get("psi"));
        for (Map<String, Object> tag : tags) {
            addRate(current, tag.get("sharePct"));
            addRate(current, tag.get("tagBadRate"));
        }
        Set<Double> previous = new LinkedHashSet<>();
        Map<String, Object> prev = map(comparison.get("previous"));
        addRate(previous, prev.get("badRate"));
        addRate(previous, prev.get("goodRate"));

        // 只把「本窗口独有」的比率算作互换：26.11% 同时出现在趋势点里时，
        // 「11-11 起升至 26.11%，本期升至 27.22%」是合法叙述，不能判成互换
        Set<Double> elsewhere = new LinkedHashSet<>();
        Set<Long> ignore = new LinkedHashSet<>();
        Map<String, Object> copy = new LinkedHashMap<>(snapshot);
        Map<String, Object> cmp = new LinkedHashMap<>(comparison);
        cmp.remove("previous");
        copy.put("comparison", cmp);
        collectNumbers(copy, elsewhere, ignore);

        List<String> errors = new ArrayList<>();
        for (String sentence : prose.split("[。；;\\n]")) {
            boolean saysCurrent = containsAny(sentence, CURRENT_HINTS);
            boolean saysPrevious = containsAny(sentence, PREVIOUS_HINTS);
            if (saysCurrent == saysPrevious) {
                // 没有窗口词，或一句话里两期都提（如「本期 22.22%，上期 27.22%」）——交给数字校验
                continue;
            }
            Matcher matcher = PERCENT.matcher(sentence);
            while (matcher.find()) {
                double value = Double.parseDouble(matcher.group(1));
                boolean inCurrent = nearAny(value, current, tolerance);
                boolean inPrevious = nearAny(value, previous, tolerance);
                boolean usedElsewhere = nearAny(value, elsewhere, tolerance);
                if (saysCurrent && !inCurrent && inPrevious && !usedElsewhere) {
                    errors.add("WINDOW_SWAP:" + matcher.group(1) + "%(本期引用了对比期值)");
                }
                if (saysPrevious && !inPrevious && inCurrent && !usedElsewhere) {
                    errors.add("WINDOW_SWAP:" + matcher.group(1) + "%(对比期引用了本期值)");
                }
            }
        }
        return errors;
    }

    private Set<Long> counts(Map<String, Object> metrics, Map<String, Object> comparison,
                             List<Map<String, Object>> tags, List<Map<String, Object>> evidence,
                             Map<String, Object> range, Map<String, Object> snapshot) {
        Set<Long> counts = new LinkedHashSet<>();
        for (String key : List.of("totalComments", "goodCount", "midCount", "badCount", "appendCount")) {
            addCount(counts, metrics.get(key));
        }
        Map<String, Object> previous = map(comparison.get("previous"));
        for (String key : List.of("totalComments", "badCount")) {
            addCount(counts, previous.get(key));
        }
        addCount(counts, comparison.get("totalDelta"));
        for (Map<String, Object> tag : tags) {
            addCount(counts, tag.get("negativeCount"));
            addCount(counts, tag.get("tagTotal"));
            addCount(counts, tag.get("negativeTotal"));
        }
        for (Map<String, Object> row : rows(snapshot.get("trend"))) {
            addCount(counts, row.get("total"));
            addCount(counts, row.get("badCount"));
        }
        for (Map<String, Object> sku : rows(snapshot.get("skus"))) {
            addCount(counts, sku.get("total"));
            addCount(counts, sku.get("badCount"));
        }
        addCount(counts, range.get("days"));
        counts.add((long) evidence.size());
        return counts;
    }

    /** 递归收集快照里的数值：比率取 0~100，计数不限。 */
    private void collectNumbers(Object node, Set<Double> rates, Set<Long> counts) {
        if (node instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                collectNumbers(value, rates, counts);
            }
            return;
        }
        if (node instanceof Iterable<?> iterable) {
            for (Object value : iterable) {
                collectNumbers(value, rates, counts);
            }
            return;
        }
        Double number = decimal(node);
        if (number == null) {
            return;
        }
        long rounded = Math.round(number);
        counts.add(rounded);
        counts.add(Math.abs(rounded));
        if (number >= 0 && number <= 100) {
            rates.add(number);
            rates.add(Math.abs(number));
        }
    }

    private void addRate(Set<Double> rates, Object value) {
        Double rate = decimal(value);
        if (rate != null) {
            rates.add(rate);
            rates.add(Math.abs(rate));
        }
    }

    private void addCount(Set<Long> counts, Object value) {
        Double count = decimal(value);
        if (count != null) {
            long rounded = Math.round(count);
            counts.add(rounded);
            counts.add(Math.abs(rounded));
        }
    }

    /**
     * 快照里的计数来自 {@code AiFactsService.metricMap}，有一部分是给人读的字符串（"180"、"22.22"）。
     * 校验必须同时吃 Number 和 String，否则会把正确数字判成不一致。
     */
    private Double decimal(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof CharSequence text) {
            String trimmed = text.toString().trim().replace(",", "");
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

    private boolean nearAny(double value, Set<Double> rates, double tolerance) {
        for (Double rate : rates) {
            if (Math.abs(rate - value) <= tolerance) {
                return true;
            }
        }
        return false;
    }

    private boolean containsAny(String text, List<String> words) {
        if (text == null) {
            return false;
        }
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(Object value) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item instanceof Map<?, ?> map) {
                    rows.add((Map<String, Object>) map);
                }
            }
        }
        return rows;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
