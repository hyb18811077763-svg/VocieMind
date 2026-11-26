package com.xiaomi.eagle.report;

import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.dto.ViewModels;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把快照 + 解读组装成前端能直接渲染的报告 JSON。
 *
 * <p>沿用旧 {@link AiDemoModels.ReportResponse} 的字段名，研判中心页面不需要为新旧两套结构写分支：
 * 数字全部来自快照（Java 算的），文字全部来自校验通过的解读，BASIC 版本则完全没有文字解读。
 */
@Service
@RequiredArgsConstructor
public class ReportPayloadService {

    private final ReportProperties properties;

    public Map<String, Object> build(Map<String, Object> snapshot, ReportModels.ReportAnalysis analysis,
                                     String mode) {
        Map<String, Object> metrics = map(snapshot.get("metrics"));
        Map<String, Object> comparison = map(snapshot.get("comparison"));
        Map<String, Object> scope = map(snapshot.get("scope"));
        Map<String, Object> scopeDetail = map(snapshot.get("scopeDetail"));
        // range 绝不能是空对象：老版本真机里 range={}，页面和 PDF 只能退回「全盘」
        Map<String, Object> range = rangeOf(snapshot, scope);
        List<Map<String, Object>> tags = rows(snapshot.get("tags"));
        List<Map<String, Object>> evidence = rows(snapshot.get("evidence"));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("type", snapshot.get("reportType"));
        report.put("startDate", range.get("start"));
        report.put("endDate", range.get("end"));
        // 范围与范围明细跟着正文走：页面标题、详情抽屉、PDF 标题都读这一份，不再各拼各的
        report.put("scope", scope);
        report.put("scopeDetail", scopeDetail);
        report.put("range", range);
        report.put("scopeLabel", ReportNarrativeService.whoOf(scope));
        report.put("simulated", true);
        report.put("metrics", metrics(metrics));
        report.put("metricStatus", snapshot.get("metricStatus"));
        report.put("metricNotes", snapshot.get("metricNotes"));
        report.put("metricSource", snapshot.get("metricSource"));
        report.put("degraded", snapshot.get("degraded"));
        report.put("comparison", comparison(comparison, range, metrics));
        report.put("skuComparison", skuComparison(snapshot));
        report.put("trend", snapshot.get("trend"));
        report.put("focusPoints", focusPoints(tags));
        report.put("quotes", quotes(evidence));
        report.put("alerts", snapshot.get("alerts"));
        report.put("insights", insights(analysis, mode, snapshot));
        report.put("headline", snapshot.get("headline"));
        report.put("conclusion", snapshot.get("conclusion"));
        report.put("factsSentence", snapshot.get("factsSentence"));
        report.put("headlines", headlines(snapshot, metrics, comparison, tags));
        report.put("status", ReportModels.MODE_FULL.equals(mode) ? "OK" : "BASIC");
        report.put("modelStatus", ReportModels.MODE_FULL.equals(mode) ? "OK" : "DEGRADED");
        report.put("cached", false);
        report.put("generatedAt", LocalDateTime.now());
        report.put("disclaimer", "数字由统计接口计算，解读由模型基于冻结快照生成。");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("report", report);
        payload.put("analysis", analysis == null ? null : Map.of(
                "summary", analysis.summary(),
                "trend", analysis.trend(),
                "risks", analysis.risks(),
                "evidenceIds", analysis.evidenceIds(),
                "suggestions", analysis.suggestions()));
        payload.put("mode", mode);
        payload.put("snapshotId", snapshot.get("snapshotId"));
        payload.put("dataVersion", snapshot.get("dataVersion"));
        payload.put("metricVersion", snapshot.get("metricVersion"));
        payload.put("metricSource", snapshot.get("metricSource"));
        payload.put("metricContractVersion", snapshot.get("metricContractVersion"));
        payload.put("metricResultVersion", snapshot.get("metricResultVersion"));
        payload.put("dataStatus", snapshot.get("dataStatus"));
        payload.put("dataStatusReasons", snapshot.get("dataStatusReasons"));
        payload.put("degraded", snapshot.get("degraded"));
        payload.put("degradedReason", snapshot.get("degradedReason"));
        payload.put("metricsAvailable", snapshot.get("metricsAvailable"));
        payload.put("headline", snapshot.get("headline"));
        payload.put("factsSentence", snapshot.get("factsSentence"));
        payload.put("conclusion", snapshot.get("conclusion"));
        payload.put("zeroComments", snapshot.get("zeroComments"));
        payload.put("dataNote", snapshot.get("dataNote"));
        payload.put("scope", scope);
        payload.put("scopeDetail", scopeDetail);
        payload.put("scopeLabel", report.get("scopeLabel"));
        payload.put("range", range);
        payload.put("metrics", metrics);
        payload.put("metricStatus", snapshot.get("metricStatus"));
        payload.put("metricNotes", snapshot.get("metricNotes"));
        payload.put("tags", tags);
        payload.put("evidence", evidence);
        return payload;
    }

    /** 旧字段一个不少（类型不变），另补 T/C/N/K 与两条派生比率：报告与看板读同一份口径。 */
    private Map<String, Object> metrics(Map<String, Object> metrics) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalComments", metrics.get("totalComments"));
        out.put("psi", metrics.get("psi"));
        out.put("goodRate", metrics.get("goodRate"));
        out.put("badRate", metrics.get("badRate"));
        out.put("goodCount", metrics.get("goodCount"));
        out.put("midCount", metrics.get("midCount"));
        out.put("badCount", metrics.get("badCount"));
        out.put("T", metrics.get("T"));
        out.put("C", metrics.get("C"));
        out.put("N", metrics.get("N"));
        out.put("K", metrics.get("K"));
        out.put("badRateNT", metrics.get("badRateNT"));
        out.put("badRateNC", metrics.get("badRateNC"));
        out.put("sentimentCoverage", metrics.get("sentimentCoverage"));
        return out;
    }

    private Map<String, Object> comparison(Map<String, Object> comparison, Map<String, Object> range,
                                           Map<String, Object> today) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", comparison.get("available"));
        out.put("previousDate", range.get("previousStart"));
        out.put("today", metrics(today));
        out.put("previous", comparison.get("previous"));
        out.put("badRateDelta", comparison.get("badRateDelta"));
        out.put("totalDelta", comparison.get("totalDelta"));
        return out;
    }

    private List<Map<String, Object>> skuComparison(Map<String, Object> snapshot) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows(snapshot.get("skus"))) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            item.put("productName", row.get("sku"));
            out.add(item);
        }
        return out;
    }

    /** 标签转成旧 FocusPoint 结构：ratio 沿用「该标签差评率」，negativeRatio 沿用「占全部负面比例」。 */
    private List<Map<String, Object>> focusPoints(List<Map<String, Object>> tags) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> tag : tags) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tagId", tag.get("tagId"));
            item.put("tagName", tag.get("tagName"));
            item.put("tagPath", tag.get("tagPath"));
            item.put("total", tag.get("tagTotal"));
            item.put("negativeCount", tag.get("negativeCount"));
            item.put("ratio", tag.get("tagBadRate"));
            item.put("negativeRatio", tag.get("sharePct"));
            item.put("sharePct", tag.get("sharePct"));
            item.put("tagBadRate", tag.get("tagBadRate"));
            item.put("negativeTotal", tag.get("negativeTotal"));
            item.put("onlyNegative", tag.get("onlyNegative"));
            out.add(item);
        }
        return out;
    }

    private List<Map<String, Object>> quotes(List<Map<String, Object>> evidence) {
        List<Map<String, Object>> out = new ArrayList<>();
        int limit = Math.min(evidence.size(), Math.max(properties.getMaxEvidence(), 1));
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = evidence.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("productTitle", row.get("sku"));
            item.put("sentimentLabel", row.get("sentimentLabel"));
            item.put("content", row.get("content"));
            item.put("tagName", row.get("tagName"));
            item.put("commentDate", row.get("commentDate"));
            out.add(item);
        }
        return out;
    }

    /** 旧页面的三张结论卡：FULL 用解读内容，BASIC 用数据事实，保证卡片不空也不编。 */
    private Map<String, Object> insights(ReportModels.ReportAnalysis analysis, String mode,
                                         Map<String, Object> snapshot) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object conclusion = snapshot.get("conclusion");
        String trendBody = analysis == null || analysis.trend().isBlank()
                ? (conclusion == null ? "本期解读未通过校验，当前为只含统计数字的基础版。"
                : conclusion + "（本期未生成模型解读，以上为统计事实）")
                : analysis.trend();
        String priorityBody = analysis == null || analysis.risks().isEmpty()
                ? "本期未生成风险清单。" : analysis.risks().get(0).detail();
        String followBody = analysis == null || analysis.suggestions().isEmpty()
                ? "建议先核对数据口径，再重新生成完整版。" : String.join("；", analysis.suggestions());

        out.put("priority", Map.of("title", analysis == null || analysis.risks().isEmpty()
                ? "本期无模型风险项" : analysis.risks().get(0).title(), "body", priorityBody));
        out.put("change", Map.of("title", ReportModels.MODE_FULL.equals(mode) ? "趋势解读" : "趋势（基础版）",
                "body", trendBody));
        out.put("follow", Map.of("title", "建议动作", "body", followBody));
        return out;
    }

    /**
     * 旧页面的几行结论：全部取权威 metrics。
     *
     * <p>这里以前用 {@code metrics.get("badRate") + "%"} 拼字符串，比率不可用时就会印出
     * 「差评率 null%」或「差评率 无」。现在按 {@code metricStatus} 译成「不可用（N/A）」，
     * 让「算不出来」和「算出来是 0」在页面上长得不一样。
     */
    private List<String> headlines(Map<String, Object> snapshot, Map<String, Object> metrics,
                                   Map<String, Object> comparison, List<Map<String, Object>> tags) {
        Map<String, Object> status = map(snapshot.get("metricStatus"));
        List<String> lines = new ArrayList<>();
        Object facts = snapshot.get("factsSentence");
        lines.add(facts != null && !String.valueOf(facts).isBlank() ? String.valueOf(facts).trim()
                : "本期评论 " + countText(metrics.get("totalComments"), status.get("totalComments"))
                + "，其中负面 " + countText(metrics.get("badCount"), status.get("badCount"))
                + "，差评率 " + rateText(metrics.get("badRate"), status.get("badRate")));
        if (Boolean.TRUE.equals(comparison.get("available")) && comparison.get("badRateDelta") != null) {
            lines.add("对比期差评率变化 " + comparison.get("badRateDelta") + " 个百分点");
        }
        if (!tags.isEmpty()) {
            lines.add("首要问题：" + tags.get(0).get("tagName") + "，占全部负面评论 "
                    + pctText(tags.get(0).get("sharePct")));
        }
        return lines;
    }

    /**
     * {@code range} 兜底：快照里没写就从 {@code scope} 还原，两者都没有才用空范围。
     *
     * <p>旧快照确实在库里躺着 {@code range={}}，历史版本详情页因此显示不出窗口；
     * 这里保证新读出的 payload 至少有 from/to。
     */
    private Map<String, Object> rangeOf(Map<String, Object> snapshot, Map<String, Object> scope) {
        Map<String, Object> range = map(snapshot.get("range"));
        if (range.get("start") != null && range.get("end") != null) {
            return range;
        }
        String from = scope.get("from") == null ? null : String.valueOf(scope.get("from"));
        String to = scope.get("to") == null ? null : String.valueOf(scope.get("to"));
        if (from == null || to == null) {
            return range;
        }
        Map<String, Object> out = new LinkedHashMap<>(range);
        out.put("start", from);
        out.put("end", to);
        out.put("from", from);
        out.put("to", to);
        out.putIfAbsent("days", java.time.temporal.ChronoUnit.DAYS.between(LocalDate.parse(from),
                LocalDate.parse(to)) + 1);
        out.put("previousStart", LocalDate.parse(from).minusDays(Long.parseLong(String.valueOf(out.get("days"))))
                .toString());
        out.put("previousEnd", LocalDate.parse(to).minusDays(Long.parseLong(String.valueOf(out.get("days"))))
                .toString());
        return out;
    }

    private String countText(Object value, Object statusValue) {
        Long count = value instanceof Number number ? number.longValue() : null;
        return ReportMetricText.countWithUnit(count, text(statusValue));
    }

    private String rateText(Object value, Object statusValue) {
        Double rate = value instanceof Number number ? number.doubleValue() : null;
        return ReportMetricText.rate(rate, text(statusValue));
    }

    private String pctText(Object value) {
        Double pct = value instanceof Number number ? number.doubleValue() : null;
        return ReportMetricText.rate(pct, null);
    }

    private String text(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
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

    /** 供发布时写日志/通知用的一行摘要。 */
    public String headlineOf(Map<String, Object> payload) {
        Object report = payload.get("report");
        if (report instanceof Map<?, ?> map && map.get("headline") != null) {
            return String.valueOf(map.get("headline"));
        }
        return null;
    }

    static LocalDate parseDate(Object value) {
        return value == null ? null : LocalDate.parse(String.valueOf(value));
    }
}
