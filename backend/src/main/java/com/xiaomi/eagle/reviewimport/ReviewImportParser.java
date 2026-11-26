package com.xiaomi.eagle.reviewimport;

import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 表格解析：只认自己的列，其它列忽略。
 *
 * <p>表头按名字匹配（中文/英文别名都收），缺列时按固定顺序退回——用户从不同系统
 * 导出的表经常多两列备注，按列号硬取会错位，按名字取又怕用户改标题，所以两者都留。
 *
 * <p>解析不抛异常：每一行的问题都变成 {@code error} 带回页面，用户能照着改；
 * 只有整份文件读不出来（不是 xlsx）才算批次失败。
 */
@Slf4j
@Component
public class ReviewImportParser {

    /** 表头别名 → 内部字段。顺序即「没有表头时的默认列顺序」。 */
    private static final String[][] COLUMNS = {
            {"平台评论ID", "来源标识", "评论ID", "review_id", "source_id", "id"},
            {"评论内容", "内容", "评论", "content", "review_content"},
            {"商品SKU", "SKU", "商品编码", "sku", "product_sku"},
            {"发表时间", "发布时间", "时间", "publish_time", "date"},
            {"评分", "星级", "score", "rating"},
            {"情感", "情感倾向", "sentiment", "label"},
            {"平台", "platform", "channel"}
    };

    private static final DateTimeFormatter[] DATETIME_FORMATS = {
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    };

    /**
     * 一行解析结果。{@code error} 非空表示这一行不用进识别服务，直接记为失败。
     */
    public record ParsedRow(int rowNo, String platformCommentId, String content, String sku,
                            String platform, LocalDateTime publishTime, Integer score,
                            String sentiment, String error) {
    }

    /** 模板里的一行，用于「下载模板」。 */
    public static List<String[]> templateRows() {
        return List.of(
                new String[]{"PLATFORM-0001", "包装破损，瓶子漏了一手", "演示护肤精华A", "2026-11-01 10:00:00", "1", "差评", "天猫"},
                new String[]{"PLATFORM-0002", "质地清爽，吸收快", "演示护肤精华A", "2026-11-02 09:30:00", "5", "好评", "京东"});
    }

    public static String[] templateHeaders() {
        return new String[]{"平台评论ID", "评论内容", "商品SKU", "发表时间", "评分", "情感", "平台"};
    }

    public List<ParsedRow> parse(InputStream in, String fileName) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(in)) {
            Sheet sheet = workbook.getSheetAt(0);
            Map<String, Integer> header = headerOf(sheet);
            List<ParsedRow> rows = new ArrayList<>();
            DataFormatter formatter = new DataFormatter(Locale.CHINA);
            for (int i = header.getOrDefault("__dataStart", 1); i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null || isBlank(row, formatter)) {
                    continue;
                }
                rows.add(parseRow(row, i + 1, header, formatter));
            }
            return rows;
        } catch (IOException | RuntimeException e) {
            throw new IOException("仅支持 .xlsx 模板（请先下载模板再填写）：" + e.getMessage(), e);
        }
    }

    private Map<String, Integer> headerOf(Sheet sheet) {
        Map<String, Integer> map = new HashMap<>();
        Row first = sheet.getRow(0);
        if (first != null) {
            DataFormatter formatter = new DataFormatter(Locale.CHINA);
            for (Cell cell : first) {
                String text = formatter.formatCellValue(cell).trim();
                for (int c = 0; c < COLUMNS.length; c++) {
                    for (String alias : COLUMNS[c]) {
                        if (alias.equalsIgnoreCase(text)) {
                            map.put(COLUMNS[c][0], cell.getColumnIndex());
                        }
                    }
                }
            }
        }
        if (map.size() < 4) {
            // 表头认不全：按模板列序兜底，并跳过首行（多半是标题行）。
            map.clear();
            for (int c = 0; c < COLUMNS.length; c++) {
                map.put(COLUMNS[c][0], c);
            }
            map.put("__dataStart", 1);
        }
        return map;
    }

    private ParsedRow parseRow(Row row, int rowNo, Map<String, Integer> header, DataFormatter formatter) {
        String sourceId = text(row, header, "平台评论ID", formatter);
        String content = text(row, header, "评论内容", formatter);
        String sku = text(row, header, "商品SKU", formatter);
        String platform = text(row, header, "平台", formatter);
        String timeText = text(row, header, "发表时间", formatter);
        String scoreText = text(row, header, "评分", formatter);
        String sentiment = text(row, header, "情感", formatter);

        String error = null;
        if (sourceId == null) {
            error = "缺少平台评论ID（来源标识是去重键，不能为空）";
        } else if (content == null) {
            error = "缺少评论内容";
        } else if (sku == null) {
            error = "缺少商品SKU";
        }
        LocalDateTime publishTime = null;
        try {
            publishTime = parseTime(timeText);
        } catch (DateTimeParseException e) {
            error = "发表日期无法解析：" + timeText;
        }
        if (error == null && publishTime == null) {
            error = "缺少发表时间";
        }
        Integer score = null;
        if (scoreText != null) {
            try {
                score = Integer.valueOf(scoreText.replaceAll("[^0-9]", ""));
                if (score < 1 || score > 5) {
                    error = "评分需在 1~5 之间：" + scoreText;
                    score = null;
                }
            } catch (NumberFormatException e) {
                error = "评分不是数字：" + scoreText;
            }
        }
        return new ParsedRow(rowNo, sourceId, content, sku, platform, publishTime, score,
                normalizeSentiment(sentiment), error);
    }

    private LocalDateTime parseTime(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        if (value.isEmpty()) {
            return null;
        }
        for (DateTimeFormatter format : DATETIME_FORMATS) {
            try {
                return LocalDateTime.parse(value, format);
            } catch (DateTimeParseException ignored) {
                // 继续试下一种格式
            }
        }
        try {
            return LocalDate.parse(value).atStartOfDay();
        } catch (DateTimeParseException e) {
            // Excel 日期单元格被格式化成别的样子时，交给调用方报错
            throw new DateTimeParseException("无法识别的日期", value, 0);
        }
    }

    private String normalizeSentiment(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.contains("差") || value.equalsIgnoreCase("negative")) {
            return "差评";
        }
        if (value.contains("好") || value.equalsIgnoreCase("positive")) {
            return "好评";
        }
        if (value.contains("中") || value.equalsIgnoreCase("neutral")) {
            return "中评";
        }
        return null;
    }

    private String text(Row row, Map<String, Integer> header, String field, DataFormatter formatter) {
        Integer column = header.get(field);
        if (column == null) {
            return null;
        }
        Cell cell = row.getCell(column);
        if (cell == null) {
            return null;
        }
        String value = formatter.formatCellValue(cell).trim();
        return value.isEmpty() ? null : value;
    }

    private boolean isBlank(Row row, DataFormatter formatter) {
        for (Cell cell : row) {
            if (cell.getCellType() != CellType.BLANK && !formatter.formatCellValue(cell).isBlank()) {
                return false;
            }
        }
        return true;
    }
}
