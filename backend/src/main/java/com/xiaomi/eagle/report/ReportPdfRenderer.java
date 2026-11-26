package com.xiaomi.eagle.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 固定模板 PDF 渲染（Apache PDFBox 2.0.30）。
 *
 * <p>为什么不用 HTML 转 PDF：容器里多一个无头浏览器/中文字体环境，部署面就多一层不确定性。
 * 这里用 PDFBox 直接画：字体从磁盘嵌入（宋体/Noto），标题、正文、表格、柱状图、折线图、
 * 证据段落全部由代码控制，同一份 JSON 永远得到同一版式，也便于逐行写单测。
 *
 * <p>渲染只读冻结快照组装出的报告 JSON（{@code report_version} 正文），不查 ES、不调模型——
 * 所以「重试只重渲染」不会让数字变一次。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReportPdfRenderer {

    public static final String CONTENT_TYPE = "application/pdf";

    private static final float MM = 72f / 25.4f;
    private static final float LINE_GAP = 3.2f;

    private static final float[] INK = {0.11f, 0.13f, 0.17f};
    private static final float[] MUTED = {0.42f, 0.45f, 0.50f};
    private static final float[] ACCENT = {0.15f, 0.35f, 0.72f};
    private static final float[] DANGER = {0.78f, 0.24f, 0.22f};
    private static final float[] RULE = {0.84f, 0.86f, 0.89f};
    private static final float[] ZEBRA = {0.96f, 0.97f, 0.98f};

    private final ReportPdfProperties properties;

    /** 渲染元信息：全部来自已发布版本，不从当前时间/当前配置推断。 */
    public record Meta(String reportType, String bizDate, String versionLabel, String mode,
                       String dataVersion, String snapshotId, String templateVersion) {
    }

    public record RenderResult(byte[] bytes, String sha256, int pageCount, String templateVersion) {
    }

    /** 渲染失败：不可重试的确定性错误（字体缺失、模板字段异常等）。 */
    public static class ReportRenderException extends RuntimeException {
        public ReportRenderException(String message) {
            super(message);
        }

        public ReportRenderException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public RenderResult render(Map<String, Object> payload, Meta meta) {
        if (!properties.fontExists()) {
            throw new ReportRenderException(properties.fontMissingMessage());
        }
        String template = meta.templateVersion() == null || meta.templateVersion().isBlank()
                ? properties.getTemplateVersion() : meta.templateVersion();
        try (PDDocument doc = new PDDocument()) {
            LoadedFont loaded = loadFont(doc);
            try {
                Canvas canvas = new Canvas(doc, loaded.font());
                drawHeader(canvas, payload, meta, template);
                drawHeadline(canvas, payload);
                drawMetrics(canvas, payload);
                drawTrend(canvas, payload);
                drawTopics(canvas, payload);
                drawRisks(canvas, payload);
                drawEvidence(canvas, payload);
                canvas.close();
                drawFooters(doc, loaded.font(), meta, template, canvas.pageCount());

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                doc.save(out);
                byte[] bytes = out.toByteArray();
                if (bytes.length < 5 || !"%PDF-".equals(new String(bytes, 0, 5, java.nio.charset.StandardCharsets.US_ASCII))) {
                    throw new ReportRenderException("PDF 输出缺少 %PDF- 头，拒绝上传");
                }
                int pages = doc.getNumberOfPages();
                if (pages < 1) {
                    throw new ReportRenderException("PDF 页数为 0，拒绝上传");
                }
                return new RenderResult(bytes, ReportDigest.sha256(bytes), pages, template);
            } finally {
                loaded.close();
            }
        } catch (IOException e) {
            throw new ReportRenderException("PDF 渲染失败：" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 字体

    private record LoadedFont(PDFont font, TrueTypeCollection collection) implements Closeable {
        @Override
        public void close() throws IOException {
            if (collection != null) {
                collection.close();
            }
        }
    }

    /**
     * 加载中文字体。{@code .ttc} 是字体集合（macOS Songti.ttc 有 8 个字体，且只有部分允许嵌入），
     * 所以不能「取第一个」，要逐面判断 fsType 再选：宋体集合第一个面是 fsType=2（禁止嵌入），
     * 直接加载会抛 "This font does not permit embedding"。
     *
     * <p>嵌入时用子集（只带实际用到的字形），全量宋体要几十 MB；集合必须在
     * {@code doc.save()} 之后再关闭——子集化发生在保存阶段。
     */
    private LoadedFont loadFont(PDDocument doc) throws IOException {
        File file = new File(properties.resolvedFontPath());
        String lower = file.getName().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".ttc") || lower.endsWith(".otc")) {
            TrueTypeCollection collection = new TrueTypeCollection(file);
            List<TrueTypeFont> fonts = new ArrayList<>();
            collection.processAllFonts(fonts::add);
            List<String> rejected = new ArrayList<>();
            for (TrueTypeFont font : fonts) {
                String problem = embeddingProblem(font);
                if (problem == null) {
                    return new LoadedFont(PDType0Font.load(doc, font, true), collection);
                }
                rejected.add(font.getName() + "(" + problem + ")");
            }
            collection.close();
            throw new ReportRenderException("字体集合里没有允许嵌入的字体：" + file + "，已检查 "
                    + rejected.size() + " 个字形库：" + rejected);
        }
        TrueTypeFont ttf;
        try (InputStream in = new FileInputStream(file)) {
            ttf = new TTFParser().parse(in);
        }
        String problem = embeddingProblem(ttf);
        if (problem != null) {
            throw new ReportRenderException("字体不允许嵌入（" + problem + "）：" + file
                    + "，请改 eagle.report.pdf.font-path 指向可嵌入的中文字体");
        }
        try (InputStream in = new FileInputStream(file)) {
            return new LoadedFont(PDType0Font.load(doc, in, true), null);
        }
    }

    /**
     * 复刻 PDFBox 的嵌入许可判断：bit1 禁止嵌入、bit9 禁止子集化。
     * 提前判断是为了给出「哪个面被拒、为什么」的信息，而不是笼统的 IOException。
     */
    private static String embeddingProblem(TrueTypeFont font) {
        try {
            org.apache.fontbox.ttf.OS2WindowsMetricsTable os2 = font.getOS2Windows();
            if (os2 == null) {
                return null;
            }
            int fsType = os2.getFsType();
            if ((fsType & 0x0002) != 0) {
                return "fsType=" + fsType + " 禁止嵌入";
            }
            if ((fsType & 0x0200) != 0) {
                return "fsType=" + fsType + " 禁止子集化";
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 版式

    /** 画布：负责分页、换行、表格与图表，页面坐标从左上往右下走。 */
    private final class Canvas implements Closeable {

        private final PDDocument doc;
        private final PDFont font;
        private final float pageWidth;
        private final float pageHeight;
        private final float margin;
        private final float bodySize;

        private PDPage page;
        private PDPageContentStream stream;
        private float y;
        private int pages;
        private int sections;

        Canvas(PDDocument doc, PDFont font) {
            this.doc = doc;
            this.font = font;
            this.pageWidth = properties.getPageWidthMm() * MM;
            this.pageHeight = properties.getPageHeightMm() * MM;
            this.margin = properties.getMarginMm() * MM;
            this.bodySize = properties.getBodyFontSize();
            newPage();
        }

        float contentWidth() {
            return pageWidth - margin * 2;
        }

        float bottomLimit() {
            return margin + 26f;
        }

        int pageCount() {
            return pages;
        }

        void newPage() {
            closeStream();
            page = new PDPage(new PDRectangle(pageWidth, pageHeight));
            doc.addPage(page);
            pages++;
            try {
                stream = new PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true);
            } catch (IOException e) {
                throw new ReportRenderException("PDF 页面创建失败", e);
            }
            y = pageHeight - margin;
        }

        /** 预留高度，不够就翻页。 */
        void ensure(float height) {
            if (y - height < bottomLimit()) {
                newPage();
            }
        }

        void gap(float height) {
            y -= height;
        }

        float textWidth(String text, float size) {
            try {
                return font.getStringWidth(text) / 1000f * size;
            } catch (IOException | IllegalArgumentException e) {
                return text.length() * size * 0.55f;
            }
        }

        /** 去掉字体没有字形的字符（emoji、生僻符号），避免 showText 抛异常整页失败。 */
        String safe(String raw) {
            if (raw == null) {
                return "";
            }
            StringBuilder out = new StringBuilder(raw.length());
            for (int i = 0; i < raw.length(); ) {
                int cp = raw.codePointAt(i);
                String ch = new String(Character.toChars(cp));
                boolean ok;
                try {
                    // PDFBox 2.x 没有 hasGlyph：用 encode 探一次，字体缺字形会抛 IllegalArgumentException
                    font.encode(ch);
                    ok = true;
                } catch (IOException | RuntimeException e) {
                    ok = false;
                }
                out.append(ok ? ch : "");
                i += Character.charCount(cp);
            }
            return out.toString();
        }

        List<String> wrap(String text, float size, float maxWidth) {
            List<String> lines = new ArrayList<>();
            for (String paragraph : safe(text).split("\n", -1)) {
                if (paragraph.isBlank()) {
                    lines.add("");
                    continue;
                }
                StringBuilder line = new StringBuilder();
                float width = 0;
                for (int i = 0; i < paragraph.length(); ) {
                    int cp = paragraph.codePointAt(i);
                    String ch = new String(Character.toChars(cp));
                    float cw = textWidth(ch, size);
                    if (width + cw > maxWidth && line.length() > 0) {
                        lines.add(line.toString());
                        line.setLength(0);
                        width = 0;
                    }
                    line.append(ch);
                    width += cw;
                    i += Character.charCount(cp);
                }
                if (line.length() > 0) {
                    lines.add(line.toString());
                }
            }
            return lines;
        }

        void text(String value, float size, float indent, float[] color) {
            if (value == null || value.isBlank()) {
                return;
            }
            setColor(color);
            for (String line : wrap(value, size, contentWidth() - indent)) {
                ensure(size + LINE_GAP);
                emit(line, margin + indent, y - size, size);
                y -= size + LINE_GAP;
            }
        }

        void emit(String line, float x, float baseline, float size) {
            try {
                stream.beginText();
                stream.setFont(font, size);
                stream.newLineAtOffset(x, baseline);
                stream.showText(line);
                stream.endText();
            } catch (IOException e) {
                throw new ReportRenderException("PDF 文本写入失败", e);
            }
        }

        void setColor(float[] rgb) {
            try {
                stream.setNonStrokingColor(rgb[0], rgb[1], rgb[2]);
            } catch (IOException e) {
                throw new ReportRenderException("PDF 颜色设置失败", e);
            }
        }

        void rect(float x, float yPos, float w, float h, float[] fill) {
            try {
                stream.setNonStrokingColor(fill[0], fill[1], fill[2]);
                stream.addRect(x, yPos, w, h);
                stream.fill();
                stream.setNonStrokingColor(INK[0], INK[1], INK[2]);
            } catch (IOException e) {
                throw new ReportRenderException("PDF 图形绘制失败", e);
            }
        }

        void line(float x1, float y1, float x2, float y2, float[] color, float width) {
            try {
                stream.setStrokingColor(color[0], color[1], color[2]);
                stream.setLineWidth(width);
                stream.moveTo(x1, y1);
                stream.lineTo(x2, y2);
                stream.stroke();
            } catch (IOException e) {
                throw new ReportRenderException("PDF 线条绘制失败", e);
            }
        }

        void sectionTitle(String title, String note) {
            ensure(40);
            gap(8);
            rect(margin, y - 2f, 3f, 13f, ACCENT);
            setColor(INK);
            // 章节序号按「实际渲染顺序」累加：没有趋势图/标签数据的版本不会出现断号（一、二、六）
            String numbered = chineseNumber(++sections) + "、" + title;
            emit(numbered, margin + 9f, y, 13f);
            if (note != null && !note.isBlank()) {
                setColor(MUTED);
                emit(note, margin + 9f + textWidth(numbered, 13f) + 8f, y, 8.5f);
            }
            y -= 10f;
            line(margin, y, pageWidth - margin, y, RULE, 0.6f);
            y -= 10f;
        }

        private static String chineseNumber(int n) {
            String[] digits = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
            if (n >= 0 && n <= 10) {
                return digits[n];
            }
            if (n < 20) {
                return "十" + digits[n - 10];
            }
            return String.valueOf(n);
        }

        /**
         * 表格：列宽按权重分配，单元格自动换行；行高由该行最高单元格决定。
         * 整行放不下时翻页并重画表头，避免数据行被切断。
         */
        void table(List<String> headers, List<List<String>> rows, float[] weights, float size) {
            float total = contentWidth();
            float[] widths = new float[weights.length];
            float sum = 0;
            for (float w : weights) {
                sum += w;
            }
            for (int i = 0; i < weights.length; i++) {
                widths[i] = total * weights[i] / sum;
            }
            drawTableRow(headers, widths, size, true);
            for (List<String> row : rows) {
                drawTableRow(row, widths, size, false);
            }
            y -= 4f;
        }

        private void drawTableRow(List<String> cells, float[] widths, float size, boolean header) {
            float cellPad = 4f;
            List<List<String>> wrapped = new ArrayList<>();
            float rowHeight = 0;
            for (int i = 0; i < widths.length; i++) {
                String value = i < cells.size() ? cells.get(i) : "";
                List<String> lines = wrap(value, size, widths[i] - cellPad * 2);
                wrapped.add(lines);
                rowHeight = Math.max(rowHeight, lines.size() * (size + 2f) + cellPad * 2);
            }
            if (y - rowHeight < bottomLimit()) {
                newPage();
                if (!header) {
                    drawTableRow(List.of(), widths, size, true);
                }
            }
            if (header) {
                rect(margin, y - rowHeight, contentWidth(), rowHeight, new float[]{0.91f, 0.93f, 0.96f});
            }
            float x = margin;
            for (int i = 0; i < widths.length; i++) {
                List<String> lines = wrapped.get(i);
                float baseline = y - cellPad - size;
                for (String lineText : lines) {
                    setColor(header ? INK : INK);
                    emit(lineText, x + cellPad, baseline, size);
                    baseline -= size + 2f;
                }
                x += widths[i];
            }
            y -= rowHeight;
            line(margin, y, pageWidth - margin, y, RULE, 0.4f);
        }

        /** 柱状图：标签 + 数值，柱高按最大值归一；用于问题分布。 */
        void barChart(List<String> labels, List<Double> values, String unit, float height) {
            float left = margin + 18f;
            float chartWidth = contentWidth() - 24f;
            ensure(height + 26f);
            float base = y - height;
            line(left, base, left + chartWidth, base, RULE, 0.8f);
            double max = 1;
            for (double v : values) {
                max = Math.max(max, v);
            }
            int n = Math.max(values.size(), 1);
            float slot = chartWidth / n;
            float barWidth = Math.min(slot * 0.55f, 42f);
            for (int i = 0; i < values.size(); i++) {
                float h = (float) (values.get(i) / max * (height - 14f));
                float x = left + slot * i + (slot - barWidth) / 2f;
                rect(x, base + 1f, barWidth, Math.max(h, 1.5f), ACCENT);
                setColor(MUTED);
                double raw = values.get(i);
                String number = raw == Math.rint(raw) ? String.format(Locale.ROOT, "%.0f", raw)
                        : String.format(Locale.ROOT, "%.1f", raw);
                String value = unit == null ? number : number + unit;
                emit(fit(value, 7.5f, barWidth + 16f), x + barWidth / 2f - textWidth(value, 7.5f) / 2f,
                        base + h + 6f, 7.5f);
                setColor(INK);
                String label = fit(labels.get(i), 8f, slot - 4f);
                emit(label, left + slot * i + (slot - textWidth(label, 8f)) / 2f, base - 10f, 8f);
            }
            y = base - 20f;
        }

        /** 折线图：单序列（评论量）+ 数据点标签；用于趋势。 */
        void lineChart(List<String> labels, List<Double> values, float height) {
            float left = margin + 18f;
            float chartWidth = contentWidth() - 24f;
            ensure(height + 30f);
            float base = y - height;
            double max = 1;
            for (double v : values) {
                max = Math.max(max, v);
            }
            line(left, base, left + chartWidth, base, RULE, 0.8f);
            line(left, base, left, y, RULE, 0.8f);
            int n = values.size();
            if (n == 0) {
                y = base - 6f;
                return;
            }
            float step = n == 1 ? chartWidth / 2f : chartWidth / (n - 1);
            float prevX = -1;
            float prevY = -1;
            for (int i = 0; i < n; i++) {
                float x = n == 1 ? left + chartWidth / 2f : left + step * i;
                float py = base + (float) (values.get(i) / max * (height - 10f));
                if (prevX >= 0) {
                    line(prevX, prevY, x, py, ACCENT, 1.4f);
                }
                rect(x - 1.8f, py - 1.8f, 3.6f, 3.6f, ACCENT);
                prevX = x;
                prevY = py;
            }
            // 只标首/中/末三个刻度，避免横轴挤在一起
            int[] ticks = n <= 3 ? new int[]{0, n - 1} : new int[]{0, n / 2, n - 1};
            for (int idx : ticks) {
                float tickWidth = n == 1 ? chartWidth / 2f : step * 1.6f + 10f;
                String label = fit(labels.get(idx), 7.5f, tickWidth);
                float x = n == 1 ? left + chartWidth / 2f : left + step * idx;
                setColor(MUTED);
                emit(label, Math.min(x, pageWidth - margin - textWidth(label, 7.5f)),
                        base - 10f, 7.5f);
                setColor(INK);
            }
            setColor(MUTED);
            emit(String.format(Locale.ROOT, "峰值 %.0f", max), left, y + 8f, 7.5f);
            setColor(INK);
            y = base - 22f;
        }

        String fit(String text, float size, float maxWidth) {
            String value = safe(text);
            if (textWidth(value, size) <= maxWidth) {
                return value;
            }
            StringBuilder out = new StringBuilder();
            float width = 0;
            for (int i = 0; i < value.length(); ) {
                int cp = value.codePointAt(i);
                String ch = new String(Character.toChars(cp));
                float cw = textWidth(ch, size);
                if (width + cw > maxWidth - size) {
                    return out.append('…').toString();
                }
                out.append(ch);
                width += cw;
                i += Character.charCount(cp);
            }
            return out.toString();
        }

        @Override
        public void close() {
            closeStream();
        }

        private void closeStream() {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException e) {
                    throw new ReportRenderException("PDF 内容流关闭失败", e);
                }
                stream = null;
            }
        }
    }

    // ------------------------------------------------------------------ 各段内容

    private void drawHeader(Canvas canvas, Map<String, Object> payload, Meta meta, String template) {
        Map<String, Object> report = map(payload.get("report"));
        String type = ReportModels.WEEKLY.equals(meta.reportType()) ? "客户之声周报" : "客户之声日报";
        String headline = text(report.get("headline"));
        /*
         * 标题必须带真实范围：以前只印「客户之声日报」，单品报告看起来和全盘没区别，
         * 读者拿到的是一份「不知道在说谁」的 PDF。范围取 report.scope（快照里冻结的那一份），
         * 与网页标题、正文 headline 同源。
         */
        Map<String, Object> scope = map(report.get("scope"));
        String scopeLabel = ReportNarrativeService.whoOf(scope);
        String title = type + " · " + scopeLabel;
        canvas.rect(canvas.margin, canvas.pageHeight - canvas.margin - 52f, canvas.contentWidth(), 52f,
                new float[]{0.15f, 0.35f, 0.72f});
        canvas.setColor(new float[]{1f, 1f, 1f});
        canvas.emit(canvas.fit(title, 20f, canvas.contentWidth() - 28f),
                canvas.margin + 14f, canvas.pageHeight - canvas.margin - 26f, 20f);
        canvas.setColor(new float[]{0.86f, 0.90f, 0.98f});
        canvas.emit(headline.isBlank() ? "数据驱动的客户之声研判" : canvas.fit(headline, 9.5f, canvas.contentWidth() - 28f),
                canvas.margin + 14f, canvas.pageHeight - canvas.margin - 42f, 9.5f);
        canvas.y = canvas.pageHeight - canvas.margin - 66f;

        List<String> metaLines = new ArrayList<>();
        metaLines.add("报告日期：" + nullSafe(meta.bizDate()));
        metaLines.add("范围：" + scopeLabel + scopeSuffix(scope, report));
        metaLines.add("版本：" + nullSafe(meta.versionLabel()));
        metaLines.add("模式：" + (ReportModels.MODE_FULL.equals(meta.mode()) ? "完整版（含 AI 解读）" : "基础版（仅统计数据）"));
        metaLines.add("数据版本：" + nullSafe(meta.dataVersion()));
        canvas.setColor(MUTED);
        for (String lineText : metaLines) {
            canvas.ensure(12f);
            canvas.emit(canvas.fit(lineText, 8.5f, canvas.contentWidth()), canvas.margin, canvas.y, 8.5f);
            canvas.y -= 11.5f;
        }
        canvas.setColor(INK);
        canvas.y -= 4f;
        canvas.line(canvas.margin, canvas.y, canvas.pageWidth - canvas.margin, canvas.y, RULE, 0.6f);
        canvas.y -= 6f;

        if (ReportModels.MODE_BASIC.equals(meta.mode())) {
            canvas.rect(canvas.margin, canvas.y - 16f, canvas.contentWidth(), 16f, new float[]{1f, 0.95f, 0.90f});
            canvas.setColor(DANGER);
            canvas.emit("本版本为降级发布：统计数字可信，AI 解读未通过校验，已按基础版发布。",
                    canvas.margin + 6f, canvas.y - 11f, 8.5f);
            canvas.setColor(INK);
            canvas.y -= 24f;
        }
        log.debug("pdf header drawn type={} version={} template={}", type, meta.versionLabel(), template);
    }

    private void drawHeadline(Canvas canvas, Map<String, Object> payload) {
        Map<String, Object> report = map(payload.get("report"));
        Map<String, Object> analysis = map(payload.get("analysis"));
        canvas.sectionTitle("关键结论", ReportModels.MODE_FULL.equals(text(payload.get("mode")))
                ? "数字来自冻结快照，结论经模型+规则双重校验" : "本段仅含统计事实");
        List<String> lines = new ArrayList<>();
        Object headlines = report.get("headlines");
        if (headlines instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                lines.add("· " + text(item));
            }
        }
        if (!lines.isEmpty()) {
            // 逐条换行：canvas.text 不解析 \n，拼成一串会把几条结论挤在同一行
            for (String line : lines) {
                canvas.text(line, canvas.bodySize, 0f, INK);
            }
            canvas.gap(4f);
        }
        String summary = text(analysis.get("summary"));
        if (summary.isBlank()) {
            summary = "本期未生成通过校验的模型解读，以下统计数字与时序图表仍可用于研判。";
        }
        canvas.text(summary, canvas.bodySize, 0f, INK);
        String trend = text(analysis.get("trend"));
        if (!trend.isBlank()) {
            canvas.gap(2f);
            canvas.text("趋势判断：" + trend, canvas.bodySize, 0f, INK);
        }
        canvas.gap(8f);
    }

    private void drawMetrics(Canvas canvas, Map<String, Object> payload) {
        Map<String, Object> report = map(payload.get("report"));
        Map<String, Object> metrics = map(report.get("metrics"));
        Map<String, Object> status = map(report.get("metricStatus"));
        canvas.sectionTitle("关键指标", "口径：本期评论全量统计");
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("评论总量", num(metrics.get("totalComments"), " 条", status.get("totalComments")),
                "好评 / 中评 / 差评",
                num(metrics.get("goodCount"), "", status.get("goodCount")) + " / "
                        + num(metrics.get("midCount"), "", status.get("midCount")) + " / "
                        + num(metrics.get("badCount"), "", status.get("badCount"))));
        rows.add(List.of("差评率", rate(metrics.get("badRate"), status.get("badRate")), "好评率",
                rate(metrics.get("goodRate"), status.get("goodRate"))));
        rows.add(List.of("净情绪指数 PSI", num(metrics.get("psi"), "", status.get("psi")), "数据范围",
                dataRange(payload, report)));
        canvas.table(List.of("指标", "本期", "指标", "本期"), rows, new float[]{1.3f, 1.1f, 1.3f, 1.1f},
                canvas.bodySize);
        canvas.gap(6f);
    }

    private void drawTrend(Canvas canvas, Map<String, Object> payload) {
        // 正文载荷把趋势放在 report.trend，老快照可能在顶层；两处都认，避免有数据却不出图
        List<Map<String, Object>> trend = rows(payload.get("trend"));
        if (trend.isEmpty()) {
            trend = rows(map(payload.get("report")).get("trend"));
        }
        if (trend.isEmpty()) {
            return;
        }
        // 标题不能落在页脚上、图和表被拆到两页：整块一起换页
        canvas.ensure(92f + 80f);
        canvas.sectionTitle("评论量趋势", "按日统计（含对比窗口）");
        List<String> labels = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (Map<String, Object> point : trend) {
            labels.add(text(point.get("period")));
            values.add(doubleOf(point.get("total"), 0d));
        }
        if (values.size() < 2) {
            // 只有一天数据时折线没有意义，画柱子更直观
            canvas.barChart(labels, values, " 条", 92f);
        } else {
            canvas.lineChart(labels, values, 92f);
        }
        canvas.gap(4f);
        List<Map<String, Object>> tail = trend.size() > 7 ? trend.subList(trend.size() - 7, trend.size()) : trend;
        List<List<String>> rows = new ArrayList<>();
        for (Map<String, Object> point : tail) {
            rows.add(List.of(text(point.get("period")), num(point.get("total"), " 条"),
                    num(point.get("badCount"), " 条"), badRateOf(point)));
        }
        canvas.table(List.of("日期", "评论量", "差评量", "差评率"), rows,
                new float[]{1.2f, 1f, 1f, 1f}, canvas.bodySize);
        canvas.gap(6f);
    }

    /** 趋势行没有 badRate 时用 badCount/total 兜底，避免整列都是「—」。 */
    private String badRateOf(Map<String, Object> point) {
        Object value = point.get("badRate");
        if (value instanceof Number number && number.doubleValue() >= 0) {
            return rate(value);
        }
        double total = num0(point.get("total"));
        double bad = num0(point.get("badCount"));
        if (total <= 0) {
            // 分母 0：当天没有评论，比率算不出来——写 N/A 而不是 0%，也不是破折号
            return ReportMetricText.NA;
        }
        return rate(bad * 100.0 / total);
    }

    /** 范围补充：{@code （数据集 ds:xxx，窗口 a~b）}；日期缺失时退化成空串而不是「null」。 */
    private String scopeSuffix(Map<String, Object> scope, Map<String, Object> report) {
        String dataset = text(scope.get("datasetKey"));
        String from = text(scope.get("from"));
        String to = text(scope.get("to"));
        if (from.isBlank() || to.isBlank()) {
            Map<String, Object> range = map(report.get("range"));
            from = text(range.get("start"));
            to = text(range.get("end"));
        }
        StringBuilder out = new StringBuilder("（");
        out.append(dataset.isBlank() ? "数据集未知" : dataset);
        if (!from.isBlank() && !to.isBlank()) {
            out.append("，窗口 ").append(from).append(" ~ ").append(to);
        }
        return out.append("）").toString();
    }

    /** 数据范围：优先 payload.range，其次 report.range / report.scope，最后用趋势首末两点。 */
    private String dataRange(Map<String, Object> payload, Map<String, Object> report) {
        for (Map<String, Object> scope : List.of(map(payload.get("range")), map(report.get("range")))) {
            String start = text(scope.get("start"));
            String end = text(scope.get("end"));
            if (!start.isBlank() && !end.isBlank()) {
                return start + " ~ " + end;
            }
        }
        Map<String, Object> declared = map(report.get("scope"));
        String from = text(declared.get("from"));
        String to = text(declared.get("to"));
        if (!from.isBlank() && !to.isBlank()) {
            return from + " ~ " + to;
        }
        List<Map<String, Object>> trend = rows(payload.get("trend"));
        if (trend.isEmpty()) {
            trend = rows(report.get("trend"));
        }
        if (!trend.isEmpty()) {
            return text(trend.get(0).get("period")) + " ~ "
                    + text(trend.get(trend.size() - 1).get("period"));
        }
        return "—";
    }

    private static double num0(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private void drawTopics(Canvas canvas, Map<String, Object> payload) {
        List<Map<String, Object>> tags = rows(payload.get("tags"));
        if (tags.isEmpty()) {
            return;
        }
        canvas.ensure(96f + 80f);
        canvas.sectionTitle("问题分布", "按负面评论量排序");
        int limit = Math.min(tags.size(), 8);
        List<String> labels = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            labels.add(text(tags.get(i).get("tagName")));
            values.add(doubleOf(tags.get(i).get("negativeCount"), 0d));
        }
        canvas.barChart(labels, values, " 条", 96f);
        canvas.gap(4f);
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Map<String, Object> tag = tags.get(i);
            rows.add(List.of(text(tag.get("tagName")), num(tag.get("tagTotal"), " 条"),
                    num(tag.get("negativeCount"), " 条"), rate(tag.get("tagBadRate")),
                    rate(tag.get("sharePct"))));
        }
        canvas.table(List.of("问题标签", "提及量", "负面量", "该标签差评率", "占全部负面"), rows,
                new float[]{1.6f, 0.9f, 0.9f, 1.1f, 1.1f}, canvas.bodySize);
        canvas.gap(6f);
    }

    private void drawRisks(Canvas canvas, Map<String, Object> payload) {
        Map<String, Object> analysis = map(payload.get("analysis"));
        List<Map<String, Object>> risks = rows(analysis.get("risks"));
        List<String> suggestions = strings(analysis.get("suggestions"));
        if (risks.isEmpty() && suggestions.isEmpty()) {
            return;
        }
        canvas.sectionTitle("风险与建议", "解读已通过结构/数字/证据校验");
        for (Map<String, Object> risk : risks) {
            canvas.ensure(40f);
            String severity = text(risk.get("severity"));
            canvas.setColor("HIGH".equalsIgnoreCase(severity) || "高".equals(severity) ? DANGER : ACCENT);
            // 标签与标题共用一个基线（y 是行顶，基线要减一个字号），否则会压到上一条的正文；
            // 标题起点按标签实际宽度算，[MEDIUM] 比 [HIGH] 宽，固定偏移会压字
            String chip = "[" + (severity.isBlank() ? "RISK" : severity) + "]";
            canvas.emit(chip, canvas.margin, canvas.y - 10f, 9f);
            canvas.setColor(INK);
            float titleX = canvas.margin + canvas.textWidth(chip, 9f) + 10f;
            canvas.emit(canvas.fit(text(risk.get("title")), 10.5f,
                            canvas.contentWidth() - (titleX - canvas.margin) - 4f),
                    titleX, canvas.y - 10f, 10.5f);
            canvas.y -= 16f;
            canvas.text(text(risk.get("detail")), canvas.bodySize, 38f, INK);
            canvas.gap(10f);
        }
        if (!suggestions.isEmpty()) {
            canvas.ensure(24f);
            canvas.setColor(ACCENT);
            canvas.emit("建议动作", canvas.margin, canvas.y - 10.5f, 10.5f);
            canvas.setColor(INK);
            canvas.y -= 16f;
            for (int i = 0; i < suggestions.size(); i++) {
                canvas.text((i + 1) + ". " + suggestions.get(i), canvas.bodySize, 6f, INK);
            }
        }
        canvas.gap(8f);
    }

    private void drawEvidence(Canvas canvas, Map<String, Object> payload) {
        List<Map<String, Object>> evidence = rows(payload.get("evidence"));
        if (evidence.isEmpty()) {
            return;
        }
        canvas.ensure(60f);
        canvas.sectionTitle("证据摘录", "原文来自快照证据集，编号可回查");
        int limit = Math.min(evidence.size(), 8);
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = evidence.get(i);
            // 拼段落时跳过空字段：早期快照没有 tagName，不能渲染成「差评 ·  · 2026-11-15」
            List<String> parts = new ArrayList<>();
            parts.add("[" + nullSafe(text(row.get("id"))) + "]");
            for (String field : new String[]{"sentimentLabel", "tagName", "commentDate"}) {
                String value = text(row.get(field));
                if (value != null && !value.isBlank()) {
                    parts.add(value);
                }
            }
            String head = String.join(" · ", parts);
            canvas.ensure(34f);
            canvas.setColor(MUTED);
            // emit 收的是基线，text() 收的是行顶：差一个字号，这里显式下移，避免压字
            canvas.emit(canvas.fit(head, 8f, canvas.contentWidth()), canvas.margin, canvas.y - 8f, 8f);
            canvas.setColor(INK);
            canvas.y -= 13f;
            canvas.text("“" + text(row.get("content")) + "”", canvas.bodySize, 6f, INK);
            canvas.gap(8f);
        }
    }

    private void drawFooters(PDDocument doc, PDFont font, Meta meta, String template, int pages) {
        for (int i = 0; i < doc.getNumberOfPages(); i++) {
            PDPage page = doc.getPage(i);
            float width = page.getMediaBox().getWidth();
            float margin = properties.getMarginMm() * MM;
            try (PDPageContentStream cs = new PDPageContentStream(doc, page,
                    PDPageContentStream.AppendMode.APPEND, true, true)) {
                cs.setStrokingColor(RULE[0], RULE[1], RULE[2]);
                cs.setLineWidth(0.5f);
                cs.moveTo(margin, margin + 16f);
                cs.lineTo(width - margin, margin + 16f);
                cs.stroke();
                cs.setNonStrokingColor(MUTED[0], MUTED[1], MUTED[2]);
                cs.beginText();
                cs.setFont(font, 7.5f);
                cs.newLineAtOffset(margin, margin + 5f);
                cs.showText("VoiceMind 客户之声智能平台 · 模板 " + template
                        + " · 数字来自冻结快照，解读经校验 · 快照 " + nullSafe(meta.snapshotId()));
                cs.endText();
                String pageLabel = "第 " + (i + 1) + " / " + pages + " 页";
                cs.beginText();
                cs.setFont(font, 7.5f);
                cs.newLineAtOffset(width - margin - font.getStringWidth(pageLabel) / 1000f * 7.5f,
                        margin + 5f);
                cs.showText(pageLabel);
                cs.endText();
            } catch (IOException e) {
                throw new ReportRenderException("PDF 页脚写入失败", e);
            }
        }
        log.debug("pdf footers drawn pages={} generatedAt={}", pages, LocalDateTime.now());
    }

    // ------------------------------------------------------------------ 取值小工具

    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? castMap(m) : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> value) {
        return (Map<String, Object>) value;
    }

    private static List<Map<String, Object>> rows(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item instanceof Map<?, ?> m) {
                    out.add(castMap(m));
                }
            }
        }
        return out;
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                String text = text(item);
                if (!text.isBlank()) {
                    out.add(text);
                }
            }
        }
        return out;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 文本字段兜底：null / 空白 / 字面量 "null"、"NaN" 一律印破折号，绝不把 Java 的 null 落到纸上。 */
    private static String nullSafe(String value) {
        if (value == null || value.isBlank()) {
            return "—";
        }
        String trimmed = value.trim();
        if ("null".equalsIgnoreCase(trimmed) || "nan".equalsIgnoreCase(trimmed)
                || "undefined".equalsIgnoreCase(trimmed)) {
            return "—";
        }
        return value;
    }

    private static String num(Object value, String unit) {
        return num(value, unit, null);
    }

    /** 带口径状态的计数：状态 N/A → {@code N/A}，缺值 → {@code 未知}；小数保留一位（PSI 等）。 */
    private static String num(Object value, String unit, Object status) {
        if (value instanceof Number number) {
            double d = number.doubleValue();
            String digits = Math.abs(d - Math.rint(d)) < 0.0001
                    ? String.format(Locale.ROOT, "%.0f", d)
                    : String.format(Locale.ROOT, "%.1f", d);
            return digits + unit;
        }
        return ReportMetricText.count(null, status == null ? null : String.valueOf(status));
    }

    private static String rate(Object value) {
        return rate(value, null);
    }

    /**
     * 比率：分母 0（状态 N/A）→ {@code N/A}，缺值 → {@code 未知}，绝不印 {@code null%}/{@code NaN%}。
     * 真机旧版本 3 的 PDF 文字层里就是 {@code 差评率 null%}，所以这里统一走 {@link ReportMetricText}。
     */
    private static String rate(Object value, Object status) {
        Double rate = value instanceof Number number ? number.doubleValue() : null;
        return ReportMetricText.rate(rate, status == null ? null : String.valueOf(status));
    }

    private static double doubleOf(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? fallback : Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}