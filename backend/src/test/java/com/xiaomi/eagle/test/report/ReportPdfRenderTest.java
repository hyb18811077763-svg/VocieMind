package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportDigest;
import com.xiaomi.eagle.report.ReportPdfProperties;
import com.xiaomi.eagle.report.ReportPdfRenderer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * PDF 渲染验收：真渲染一份小报告，不碰 OSS、不碰模型。
 *
 * <p>断言的是「能交付」的四件事：文件头、页数、中文文本可抽取（ToUnicode 正常，不是方框）、
 * 以及 sha256 与实际字节一致——因为上传后要拿这个摘要核对对象。
 */
class ReportPdfRenderTest {

    private static ReportPdfProperties properties;

    @BeforeAll
    static void setup() {
        properties = new ReportPdfProperties();
        // 与生产默认同一套候选：测试若另用一套字体，结论就不能代表发布出去的 PDF
        List<String> candidates = new ArrayList<>();
        candidates.add(System.getProperty("eagle.report.pdf.font-path"));
        candidates.addAll(List.of(new ReportPdfProperties().defaultCandidates()));
        String font = firstExisting(candidates.toArray(new String[0]));
        properties.setFontPath(font);
        properties.setBodyFontSize(10.5f);
    }

    private static String firstExisting(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank() && new File(candidate).isFile()) {
                return candidate;
            }
        }
        return "/nonexistent";
    }

    @Test
    void rendersChineseReportWithRealFont() throws Exception {
        assumeTrue(properties.fontExists(), "本机没有可用的 PDF 字体，跳过（Linux 需装 Noto CJK）");

        ReportPdfRenderer renderer = new ReportPdfRenderer(properties);
        ReportPdfRenderer.RenderResult result = renderer.render(payload(), new ReportPdfRenderer.Meta(
                "DAILY", "2026-11-13", "v3", "FULL", "ds-20261113-01", "1024",
                properties.getTemplateVersion()));

        byte[] bytes = result.bytes();
        assertTrue(bytes.length > 2000, "PDF 太小，疑似内容没画上：" + bytes.length);
        assertEquals("%PDF-", new String(bytes, 0, 5, StandardCharsets.US_ASCII));
        assertTrue(result.pageCount() >= 1);
        assertTrue(result.sha256().matches("[0-9a-f]{64}"), "摘要必须是 64 位十六进制");
        assertEquals(ReportDigest.sha256(bytes), result.sha256());
        assertEquals(properties.getTemplateVersion(), result.templateVersion());

        try (PDDocument doc = PDDocument.load(bytes)) {
            String text = new PDFTextStripper().getText(doc);
            assertTrue(text.contains("客户之声"), "缺少报告标题，实际文本片段：" + head(text));
            assertTrue(text.contains("关键指标"), "缺少指标章节：" + head(text));
            assertTrue(text.contains("差评率"), "缺少指标字段：" + head(text));
            assertTrue(text.contains("包装破损"), "缺少证据段落：" + head(text));
            assertTrue(text.contains("第 1 / "), "缺少页码页脚：" + head(text));
            assertFalse(text.contains("\uFFFD"), "出现乱码，字体/编码有问题");

            // 章节序号按实际渲染顺序累加：不能出现「一、二、六」这种断号
            String[] titles = {"一、关键结论", "二、关键指标", "三、评论量趋势", "四、问题分布",
                    "五、风险与建议", "六、证据摘录"};
            int cursor = -1;
            for (String title : titles) {
                int at = text.indexOf(title);
                assertTrue(at > cursor, "章节顺序/编号异常，找不到或错位：" + title + " → " + head(text));
                cursor = at;
            }
        }
    }

    @Test
    void missingSectionsDoNotLeaveNumberGaps() throws Exception {
        assumeTrue(properties.fontExists(), "本机没有可用的 PDF 字体，跳过");

        // 只有一天数据、没有标签聚合：趋势改柱状图，问题分布整段不渲染，编号仍要连续
        Map<String, Object> payload = payload();
        payload.remove("tags");
        payload.put("trend", List.of(Map.of("period", "11-13", "total", 54, "badCount", 8)));

        ReportPdfRenderer.RenderResult result = new ReportPdfRenderer(properties)
                .render(payload, new ReportPdfRenderer.Meta("DAILY", "2026-11-13", "v1", "BASIC",
                        "ds-1", "1", properties.getTemplateVersion()));
        try (PDDocument doc = PDDocument.load(result.bytes())) {
            String text = new PDFTextStripper().getText(doc);
            assertTrue(text.contains("三、评论量趋势"), "单点趋势也必须出图：" + head(text));
            assertFalse(text.contains("…"), "刻度标签不该被截成省略号：" + head(text));
            // 跳过任何一段都不能留空号：把出现的章节号取出来，必须正好是 1..n
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("([一二三四五六七八九十]+)、").matcher(text);
            java.util.List<Integer> numbers = new ArrayList<>();
            while (m.find()) {
                numbers.add(chineseToInt(m.group(1)));
            }
            assertFalse(numbers.isEmpty(), "没抽到任何章节标题：" + head(text));
            for (int i = 0; i < numbers.size(); i++) {
                assertEquals(i + 1, numbers.get(i).intValue(),
                        "章节编号断号/重复：" + numbers + " → " + head(text));
            }
        }
    }

    private static int chineseToInt(String numeral) {
        String digits = "零一二三四五六七八九";
        if ("十".equals(numeral)) {
            return 10;
        }
        if (numeral.startsWith("十")) {
            return 10 + digits.indexOf(numeral.charAt(1));
        }
        return digits.indexOf(numeral.charAt(0));
    }

    @Test
    void reportsMissingFontInsteadOfSilentlyRenderingBoxes() {
        ReportPdfProperties missing = new ReportPdfProperties();
        missing.setFontPath("/tmp/definitely-not-a-font-" + System.nanoTime() + ".ttf");
        ReportPdfRenderer renderer = new ReportPdfRenderer(missing);
        ReportPdfRenderer.ReportRenderException error = org.junit.jupiter.api.Assertions.assertThrows(
                ReportPdfRenderer.ReportRenderException.class,
                () -> renderer.render(payload(), new ReportPdfRenderer.Meta("DAILY", "2026-11-13", "v1",
                        "BASIC", "ds-1", "1", "report-pdf-v1")));
        assertTrue(error.getMessage().contains("字体"), error.getMessage());
    }

    /** 与真实正文同构的最小 payload：字段名必须和 payloadService 产出一致。 */
    private Map<String, Object> payload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", "FULL");
        payload.put("dataVersion", "ds-20261113-01");

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("headline", "差评集中在包装破损，需优先处理物流环节");
        report.put("headlines", List.of("包装破损占比 42.1%，环比上升 6 个百分点",
                "味道刺鼻集中在精华类目", "好评率稳定在 61%"));
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalComments", 428);
        metrics.put("goodCount", 261);
        metrics.put("midCount", 92);
        metrics.put("badCount", 75);
        metrics.put("badRate", 17.52);
        metrics.put("goodRate", 60.98);
        metrics.put("psi", -0.21);
        report.put("metrics", metrics);
        payload.put("report", report);

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("summary", "本期舆情整体平稳，差评主要由包装破损与物流时效引发，"
                + "建议先解决包装与到货延迟，再评估产品配方问题。");
        analysis.put("trend", "差评量较上期上升 12%，集中在周末促销后的到货高峰。");
        analysis.put("risks", List.of(
                Map.of("severity", "HIGH", "title", "包装破损引发集中差评",
                        "detail", "42 条差评提到外箱塌陷、瓶身漏液，集中在华东仓发货批次。"),
                Map.of("severity", "MEDIUM", "title", "味道刺鼻的负面提及上升",
                        "detail", "精华类目有 11 条提到酒精味偏重，需核对批次配方。")));
        analysis.put("suggestions", List.of("华东仓外箱加一层缓冲并复核封箱", "对涉事批次做留样复检",
                "在详情页补充气味说明，降低预期偏差"));
        payload.put("analysis", analysis);

        payload.put("range", Map.of("start", "2026-11-06", "end", "2026-11-13"));

        List<Map<String, Object>> trend = new ArrayList<>();
        String[] days = {"11-07", "11-08", "11-09", "11-10", "11-11", "11-12", "11-13"};
        int[] totals = {52, 61, 58, 66, 74, 63, 54};
        int[] bads = {8, 11, 9, 12, 16, 11, 8};
        for (int i = 0; i < days.length; i++) {
            trend.add(Map.of("period", days[i], "total", totals[i], "badCount", bads[i],
                    "badRate", Math.round(bads[i] * 10000.0 / totals[i]) / 100.0));
        }
        payload.put("trend", trend);

        List<Map<String, Object>> tags = new ArrayList<>();
        String[] names = {"包装破损", "物流时效", "味道刺鼻", "客服响应", "价格波动", "赠品缺失"};
        int[] negatives = {42, 26, 11, 7, 5, 3};
        for (int i = 0; i < names.length; i++) {
            tags.add(Map.of("tagName", names[i], "tagTotal", negatives[i] * 2,
                    "negativeCount", negatives[i], "tagBadRate", 33.3, "sharePct", 44.7));
        }
        payload.put("tags", tags);

        payload.put("evidence", List.of(
                Map.of("id", "c1024", "sentimentLabel", "差评", "tagName", "包装破损",
                        "commentDate", "2026-11-11", "content",
                        "收到的时候外箱已经塌了，瓶子漏了一半，精华全洒在盒子里，太失望了。"),
                Map.of("id", "c1088", "sentimentLabel", "差评", "tagName", "味道刺鼻",
                        "commentDate", "2026-11-12", "content",
                        "打开有一股很冲的酒精味，用了一次就不敢再上脸了。")));
        return payload;
    }

    private static String head(String text) {
        String flat = text.replace("\n", " ");
        return flat.length() <= 160 ? flat : flat.substring(0, 160) + "…";
    }
}