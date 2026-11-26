package com.xiaomi.eagle.collect.micrawler;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可控 HTTP 数据源（仅验证环境）。
 *
 * <p>用于验证真实下载与解析链路，不冒充任何业务平台：
 * <ul>
 *   <li>{@code mode=normal} 正常返回固定样本；</li>
 *   <li>{@code mode=slow} 故意慢响应，验证超时与失败原因；</li>
 *   <li>{@code mode=broken} 返回非 JSON，验证来源格式变化的识别；</li>
 *   <li>{@code mode=empty} 返回空列表，验证空数据的归档口径。</li>
 * </ul>
 * 默认关闭，需要 {@code eagle.collect.v3.enabled=true} 且 {@code eagle.collect.v3.demo-source-enabled=true} 才注册。
 */
@RestController
@RequestMapping("/api/collect/demo-source/reviews")
// 两个开关都开才注册：V3 整体关闭时，验证用的样本源也不该对外暴露
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = {"enabled", "demo-source-enabled"}, havingValue = "true")
public class CollectDemoSourceController {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String[] CONTENTS = {
            "屏幕显示细腻，续航一天没问题，拍照也很清晰。",
            "运行流畅，手感不错，包装完好，物流很快。",
            "整体一般，广告有点多，其他功能正常。",
            "发热明显，充电慢，售后响应慢，不太满意。",
            "外观漂亮，性价比高，值得推荐。",
            "拍照偏色，夜景噪点多，系统偶尔卡顿。"
    };

    private static final int[] SCORES = {5, 5, 3, 1, 5, 2};

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> reviews(@RequestParam(defaultValue = "1001") String sku,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "10") int size,
                                          @RequestParam(defaultValue = "normal") String mode,
                                          @RequestParam(required = false) String date) throws Exception {
        // auto：按「商品|日期」查控制面开关。验收要让某一天稳定失败、再恢复，
        // 又不能改任务上的目标地址（补偿必须沿用原范围），所以开关放在源这一侧。
        if ("auto".equalsIgnoreCase(mode)) {
            mode = CollectDemoSwitchController.modeOf(sku, date);
        }
        if ("slow".equalsIgnoreCase(mode)) {
            // 超过员工侧读超时，用来验证「采集超时 → 结构化失败原因」
            Thread.sleep(8_000);
        }
        if ("broken".equalsIgnoreCase(mode)) {
            return ResponseEntity.ok("{\"data\":{\"sku\":\"" + sku + "\",\"reviews\":[{\"id\":\"x\"");
        }
        // 按日抓取：每天固定 12 条，ID 带日期，不同日期的数据互不重叠
        int total = "empty".equalsIgnoreCase(mode) ? 0 : (date == null || date.isBlank() ? 42 : 12);
        int from = (Math.max(page, 1) - 1) * Math.max(size, 1);
        List<Map<String, Object>> reviews = new ArrayList<>();
        String idPrefix = date == null || date.isBlank() ? "demo-" + sku + "-" : "demo-" + sku + "-" + date + "-";
        for (int i = from; i < Math.min(from + Math.max(size, 1), total); i++) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", idPrefix + (i + 1));
            item.put("content", CONTENTS[i % CONTENTS.length]);
            item.put("score", SCORES[i % SCORES.length]);
            item.put("publishTime", date == null || date.isBlank()
                    ? LocalDateTime.now().minusDays(i % 7).withNano(0).format(TS)
                    : java.time.LocalDate.parse(date).atTime(10, 0).format(TS));
            reviews.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sku", sku);
        data.put("title", "可控样本商品 " + sku);
        data.put("page", Math.max(page, 1));
        data.put("size", Math.max(size, 1));
        data.put("total", total);
        data.put("reviews", reviews);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("message", "success");
        body.put("data", data);
        return ResponseEntity.status(HttpStatus.OK)
                .contentType(MediaType.APPLICATION_JSON)
                .body(toJson(body));
    }

    /** 手写最小 JSON：样本固定，不引额外序列化依赖。 */
    @SuppressWarnings("unchecked")
    private static String toJson(Map<String, Object> body) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : body.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(e.getKey()).append("\":");
            appendValue(sb, e.getValue());
        }
        return sb.append('}').toString();
    }

    @SuppressWarnings("unchecked")
    private static void appendValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof Map) {
            sb.append(toJson((Map<String, Object>) value));
        } else if (value instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object item : (List<Object>) value) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendValue(sb, item);
            }
            sb.append(']');
        } else {
            sb.append('"').append(String.valueOf(value)
                    .replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")).append('"');
        }
    }
}
