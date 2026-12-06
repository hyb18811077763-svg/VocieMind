package com.xiaomi.eagle.report;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.Locale;

/**
 * PDF 渲染配置。
 *
 * <p>中文 PDF 不能用 PDFBox 内置的 Helvetica，否则页面上全是方框，必须嵌入真实中文字体。
 *
 * <p>默认顺序先保证「PDF 文本可检索」，再考虑字形偏好：PDFBox 2.x 生成 ToUnicode 时按字形
 * 反查最小码位，macOS 的 Songti/STHeiti 把「一、二、日、目、鼻」等字与康熙部首共用一个字形，
 * 反查会得到 U+2F00 ⼀ 这类部首码位——肉眼看没问题，但在 PDF 里搜「一、」搜不到、复制出来是部首。
 * 所以 macOS 首选 {@code Arial Unicode.ttf}（同为中文字体且能正反查）；要宋体外观时把
 * {@code eagle.report.pdf.font-path} 指到 {@code Songti.ttc}（此时文本抽取会带部首别名）。
 * Linux 首选 Noto Sans CJK，最后才是 DejaVu（无中文字形，仅保证不崩）。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "eagle.report.pdf")
public class ReportPdfProperties {

    /** 固定模板版本：模板改了必须换版本号，便于核对历史文件由哪版模板生成。 */
    private String templateVersion = "report-pdf-v1";

    /** 中文字体文件（.ttf/.otf/.ttc）；留空按操作系统取默认值。 */
    private String fontPath = "";

    /** 正文字号。 */
    private float bodyFontSize = 10.5f;

    /** A4 毫米尺寸。 */
    private float pageWidthMm = 210f;
    private float pageHeightMm = 297f;

    /** 页边距（毫米）。 */
    private float marginMm = 18f;

    /** 实际使用的字体路径：配置优先，否则按系统默认。 */
    public String resolvedFontPath() {
        if (fontPath != null && !fontPath.isBlank()) {
            return fontPath.trim();
        }
        for (String candidate : defaultCandidates()) {
            if (new File(candidate).isFile()) {
                return candidate;
            }
        }
        // 都不存在时返回首个候选，报错信息里带上具体路径方便排查
        String[] candidates = defaultCandidates();
        return candidates.length == 0 ? "" : candidates[0];
    }

    /**
     * 默认字体候选：macOS 先 Arial Unicode（可检索）→ 宋体 → 华文黑体（外观优先，文本抽取带部首别名），
     * Linux 先 Noto CJK / 文泉驿，最后才是 DejaVu（无中文字形，只保证不崩）。
     */
    public String[] defaultCandidates() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            return new String[]{
                    "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
                    "/System/Library/Fonts/Supplemental/Songti.ttc",
                    "/System/Library/Fonts/STHeiti Light.ttc",
                    "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"};
        }
        return new String[]{
                "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
                "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
                "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
                "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"};
    }

    /** 字体缺失或不可读时给运维的提示（含当前路径与改法）。 */
    public String fontMissingMessage() {
        String path = resolvedFontPath();
        String hint = path.toLowerCase(Locale.ROOT).contains("dejavu")
                ? "DejaVuSans 不含中文字形，请把 eagle.report.pdf.font-path 指向 Noto Sans CJK / 文泉驿等中文字体"
                : "请把 eagle.report.pdf.font-path 指向可读的中文字体文件（.ttf/.otf/.ttc）";
        return "PDF 中文字体不可用：" + path + "（" + hint + "）";
    }

    public boolean fontExists() {
        return new File(resolvedFontPath()).isFile();
    }
}
