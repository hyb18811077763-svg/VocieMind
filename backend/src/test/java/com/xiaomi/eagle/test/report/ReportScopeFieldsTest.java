package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportMetricText;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNarrativeService;
import com.xiaomi.eagle.report.ReportPdfProperties;
import com.xiaomi.eagle.report.ReportPdfRenderer;
import com.xiaomi.eagle.report.ReportPayloadService;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.report.ReportScopeBlocks;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 范围块与数值文案：同一份快照必须同时驱动在线正文与 PDF，且两边的字面量完全一致。
 *
 * <p>真机缺陷：任务指定 SKU 7002，详情 {@code scopeSku=7002}，但正文标题写「全盘」、
 * {@code range={}}、{@code scopeDetail=null}。根因是三处各自拼字段。这里钉住四件事：
 * <ol>
 *   <li>payload 一定有 {@code scope} / {@code scopeDetail}，{@code range} 不是空对象；</li>
 *   <li>有 SKU 时标题不是「全盘」，PDF 标题带「SKU 7002」；</li>
 *   <li>分母 0 → {@code N/A}、缺值 → {@code 未知}，正文与 PDF 文字层同一措辞；</li>
 *   <li>PDF 文字层里不出现 {@code null} / {@code NaN}（旧版本 3 印过「差评率 null%」）。</li>
 * </ol>
 */
class ReportScopeFieldsTest {

    private static ReportPdfProperties pdfProperties;

    @BeforeAll
    static void setUpFont() {
        pdfProperties = new ReportPdfProperties();
        List<String> candidates = new ArrayList<>();
        candidates.add(System.getProperty("eagle.report.pdf.font-path"));
        candidates.addAll(List.of(new ReportPdfProperties().defaultCandidates()));
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank() && new File(candidate).isFile()) {
                pdfProperties.setFontPath(candidate);
                break;
            }
        }
        pdfProperties.setBodyFontSize(10.5f);
    }

    // ------------------------------------------------------------------ 范围字段

    @Test
    @DisplayName("payload 带 scope/scopeDetail，range 非空；有 SKU 时标题写「SKU 7002」不写「全盘」")
    void payloadCarriesScopeAndDetail() {
        Map<String, Object> payload = payload("7002", 12L, 3L, 25.0, "OK");

        Map<String, Object> report = map(payload.get("report"));
        Map<String, Object> scope = map(report.get("scope"));
        Map<String, Object> detail = map(report.get("scopeDetail"));
        Map<String, Object> range = map(report.get("range"));

        assertEquals("7002", scope.get("sku"), "scope.sku 必须来自实际查询范围");
        assertEquals("SKU 7002", scope.get("label"), "标题用名字：单品写 SKU 号");
        assertEquals("ds:美妆:official", scope.get("datasetKey"));
        assertEquals("2026-11-25", scope.get("from"));
        assertEquals("2026-11-25", scope.get("to"));
        assertEquals("Asia/Shanghai", scope.get("timezone"));

        assertEquals(List.of("7002"), detail.get("skus"), "scopeDetail 必须列出解析到的 SKU");
        assertEquals("SKU 7002", detail.get("label"));
        assertEquals("2026-11-25", detail.get("bizDate"));
        assertNotNull(detail.get("scopeKey"), "scopeDetail 不能只在拿到官方凭据时才有");

        assertFalse(range.isEmpty(), "range 不能是空对象");
        assertEquals("2026-11-25", range.get("start"));
        assertEquals("2026-11-25", range.get("end"));
        assertEquals(1L, range.get("days"));

        String headline = text(payload.get("headline"));
        assertTrue(headline.startsWith("SKU 7002"), "正文标题必须点名 SKU：" + headline);
        assertFalse(headline.contains("全盘"), "已选 SKU 时禁止回退成「全盘」：" + headline);

        // 顶层也带着同一份范围，详情页/PDF 不必各拼一次
        assertEquals("7002", map(payload.get("scope")).get("sku"));
        assertEquals("SKU 7002", payload.get("scopeLabel"));
    }

    @Test
    @DisplayName("全盘报告才写「全盘」：无 SKU 的范围标题如实写全盘")
    void wholeDatasetStillSaysWholeDataset() {
        Map<String, Object> payload = payload(null, 12L, 3L, 25.0, "OK");

        Map<String, Object> scope = map(map(payload.get("report")).get("scope"));
        assertEquals(Boolean.TRUE, scope.get("wholeDataset"));
        assertEquals("全盘", scope.get("label"));
        assertTrue(text(payload.get("headline")).startsWith("全盘"), text(payload.get("headline")));
    }

    // ------------------------------------------------------------------ 数值兜底

    @Test
    @DisplayName("分母 0：正文与 PDF 文字层都是 N/A，不是 0% 也不是 null%")
    void zeroDenominatorRendersNaEverywhere() {
        Map<String, Object> payload = payload("7002", 0L, 0L, null, "N/A");

        String facts = text(payload.get("factsSentence"));
        assertTrue(facts.contains("N/A"), "正文必须写 N/A：" + facts);
        assertFalse(facts.contains("0.00%"), "分母 0 不能写成 0%：" + facts);

        String pdf = pdfText(payload);
        assertTrue(pdf.contains("N/A"), "PDF 文字层必须写 N/A：" + head(pdf));
        assertFalse(pdf.contains("null"), "PDF 不能印 null：" + context(pdf, "null"));
        assertFalse(pdf.contains("NaN"), "PDF 不能印 NaN：" + context(pdf, "NaN"));
    }

    @Test
    @DisplayName("缺值：正文与 PDF 都写「未知」，不带 null/NaN")
    void missingValueRendersUnknownEverywhere() {
        // badRate 缺失 + 状态 UNKNOWN：不是 0，也不是「无法计算」
        Map<String, Object> payload = payload("7002", null, null, null, "UNKNOWN");

        String facts = text(payload.get("factsSentence"));
        assertTrue(facts.contains(ReportMetricText.UNKNOWN), "正文必须写「未知」：" + facts);

        String pdf = pdfText(payload);
        assertTrue(pdf.contains(ReportMetricText.UNKNOWN), "PDF 文字层必须写「未知」：" + head(pdf));
        assertFalse(pdf.contains("null"), "PDF 不能印 null：" + context(pdf, "null"));
        assertFalse(pdf.contains("NaN"), "PDF 不能印 NaN：" + context(pdf, "NaN"));
        assertEquals(facts, text(payload.get("factsSentence")), "正文只有一份事实句");
    }

    @Test
    @DisplayName("格式化入口：0/计数/比率/缺值四种情形各归各位")
    void metricTextRules() {
        assertEquals("N/A", ReportMetricText.rate(null, "N/A"));
        assertEquals("N/A", ReportMetricText.rate(Double.NaN, "N/A"));
        assertEquals("未知", ReportMetricText.rate(null, null));
        assertTrue(ReportMetricText.rate(null, "UNKNOWN").startsWith("未知"));
        assertEquals("25.00%", ReportMetricText.rate(25.0, "OK"));
        assertEquals("0", ReportMetricText.count(0L, "ZERO"));
        assertEquals("12 条", ReportMetricText.countWithUnit(12L, "OK"));
        assertEquals("N/A", ReportMetricText.countWithUnit(null, "N/A"));
        assertEquals("未知", ReportMetricText.sanitize("null"));
        assertEquals("未知", ReportMetricText.sanitize(" NaN "));
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 构造一份和真实链路同构的 payload：
     * 范围由 {@link ReportScopeBlocks} 生成 → 事实句由 {@link ReportNarrativeService} 生成
     * → 正文由 {@link ReportPayloadService} 组装（与线上同一个类）。
     */
    private Map<String, Object> payload(String sku, Long total, Long bad, Double badRate, String rateStatus) {
        ReportModels.Readiness.Scope scope = ReportScopeBlocks.of("ds:美妆:official", sku, null,
                LocalDate.of(2026, 11, 25), LocalDate.of(2026, 11, 25), "rev-abc1234567890");

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalComments", total);
        metrics.put("badCount", bad);
        metrics.put("badRate", badRate);
        metrics.put("goodCount", total == null ? null : total);
        metrics.put("midCount", total == null ? null : 0L);
        metrics.put("psi", null);

        Map<String, Object> status = new LinkedHashMap<>();
        String countStatus = total == null ? "UNKNOWN" : "ZERO".equals(rateStatus) ? "ZERO" : "OK";
        status.put("totalComments", total == null ? "UNKNOWN" : countStatus);
        status.put("badCount", bad == null ? "UNKNOWN" : countStatus);
        status.put("badRate", rateStatus);
        status.put("goodCount", total == null ? "UNKNOWN" : countStatus);
        status.put("midCount", total == null ? "UNKNOWN" : countStatus);
        status.put("psi", "UNKNOWN");

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("reportType", "DAILY");
        snapshot.put("bizDate", "2026-11-25");
        snapshot.put("scopeKey", scope.datasetKey() + (sku == null ? "" : "|sku:" + sku));
        snapshot.put("scope", ReportScopeBlocks.scopeMap(scope));
        snapshot.put("range", ReportScopeBlocks.rangeMap(scope));
        snapshot.put("scopeDetail", ReportScopeBlocks.detailMap(scope, null, List.of(), Map.of(), null, null));
        snapshot.put("metrics", metrics);
        snapshot.put("metricStatus", status);
        snapshot.put("metricNotes", Map.of());
        snapshot.put("comparison", Map.of("available", false));

        ReportNarrativeService narrative = new ReportNarrativeService();
        ReportNarrativeService.Facts facts = narrative.factsOf(snapshot);
        snapshot.put("headline", facts.headline());
        snapshot.put("factsSentence", facts.factsSentence());
        snapshot.put("conclusion", facts.conclusion());
        snapshot.put("zeroComments", total != null && total == 0L);

        Map<String, Object> payload = new ReportPayloadService(new ReportProperties())
                .build(snapshot, null, ReportModels.MODE_BASIC);
        // 正文构件本身没有 analysis，补一个空解读，渲染路径与线上一致
        payload.put("analysis", Map.of());
        return payload;
    }

    private String pdfText(Map<String, Object> payload) {
        assumeTrue(pdfProperties.fontExists(), "本机没有可用的 PDF 字体，跳过（Linux 需装 Noto CJK）");
        ReportPdfRenderer.RenderResult result = new ReportPdfRenderer(pdfProperties)
                .render(payload, new ReportPdfRenderer.Meta("DAILY", "2026-11-25", "v6", "BASIC",
                        String.valueOf(payload.get("dataVersion")), "snap-1",
                        pdfProperties.getTemplateVersion()));
        try (PDDocument doc = PDDocument.load(result.bytes())) {
            return new PDFTextStripper().getText(doc);
        } catch (Exception e) {
            throw new IllegalStateException("PDF 文字层抽取失败", e);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 打印命中位置前后 100 字，便于定位是哪个字段漏了兜底。 */
    private static String context(String text, String needle) {
        int i = text.indexOf(needle);
        if (i < 0) {
            return "（未命中）";
        }
        int from = Math.max(0, i - 100);
        int to = Math.min(text.length(), i + 100);
        return text.substring(from, to).replace("\n", " ");
    }

    private static String head(String text) {
        String flat = text.replace("\n", " ");
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
