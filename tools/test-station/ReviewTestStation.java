import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 独立中文评论测试站（联调用，不依赖任何框架）。
 *
 * <p>为什么单独起一个进程：验收要证明「现有 Java 爬虫主动 HTTP 取数 → 清洗 → NLP → 索引 → 看板」这条链路可用，
 * 而不是证明某个第三方站点还能访问。测试站只读固定 fixture，行为可预测：
 * <ul>
 *   <li>只监听回环地址，不对外；端口默认 18082，与 {@code eagle.collect.v3.allowed-ports} 对齐；</li>
 *   <li>按 sku + date 过滤，每页固定 {@value #PAGE_SIZE} 条，超出返回空数组（空页是正式行为，不是错误）；</li>
 *   <li>每行日志只记 sku / date / page / 返回条数，不打印正文（正文里有联调用的中文样本，不需要入日志）。</li>
 * </ul>
 *
 * <p>运行：{@code java tools/test-station/ReviewTestStation.java [port]}
 * 数据：{@code tools/test-station/fixtures/reviews.json}
 */
public final class ReviewTestStation {

    private static final int PAGE_SIZE = 4;
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18082;
        Path fixture = fixturePath(args);
        List<Map<String, String>> reviews = loadFixture(fixture);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);

        server.createContext("/health", ex -> respond(ex, 200, "{\"status\":\"ok\"}"));
        server.createContext("/reviews", ex -> {
            Map<String, String> q = query(ex.getRequestURI());
            String sku = q.get("sku");
            String date = q.get("date");
            int page = parseInt(q.getOrDefault("page", "1"), 1);
            if (sku == null || sku.isBlank() || date == null || date.isBlank()) {
                log("reject missing sku/date page=" + page);
                respond(ex, 400, "{\"error\":\"sku 与 date 必填\"}");
                return;
            }
            List<Map<String, String>> matched = new ArrayList<>();
            for (Map<String, String> r : reviews) {
                if (sku.equals(r.get("sku")) && date.equals(r.get("date"))) {
                    matched.add(r);
                }
            }
            int from = Math.max(0, (page - 1) * PAGE_SIZE);
            int to = Math.min(matched.size(), from + PAGE_SIZE);
            List<Map<String, String>> slice = from >= matched.size() ? List.of() : matched.subList(from, to);
            log("sku=" + sku + " date=" + date + " page=" + page + " items=" + slice.size()
                    + " matched=" + matched.size());
            respond(ex, 200, json(sku, slice));
        });
        server.start();
        System.out.println("[test-station] listening on http://127.0.0.1:" + port
                + " fixture=" + fixture + " reviews=" + reviews.size() + " pageSize=" + PAGE_SIZE);
        System.out.flush();
    }

    /** 组装契约响应：{@code {"data":{"sku":..,"title":..,"reviews":[{id,content,publishTime,score}]}}}。 */
    private static String json(String sku, List<Map<String, String>> items) {
        StringBuilder sb = new StringBuilder("{\"data\":{\"sku\":\"").append(escape(sku))
                .append("\",\"title\":\"联调用洁面乳\",\"reviews\":[");
        for (int i = 0; i < items.size(); i++) {
            Map<String, String> r = items.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":\"").append(escape(r.get("id"))).append("\",\"content\":\"")
                    .append(escape(r.get("content"))).append("\",\"publishTime\":\"")
                    .append(escape(r.get("publishTime"))).append("\",\"score\":")
                    .append(r.getOrDefault("score", "0")).append('}');
        }
        return sb.append("]}}").toString();
    }

    private static List<Map<String, String>> loadFixture(Path path) throws IOException {
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        // 只为「固定 fixture」写的最小解析：数组里的对象、值为字符串或数字。
        // 不用第三方 JSON 库，是为了让测试站能用一个文件直接跑起来。
        List<Map<String, String>> out = new ArrayList<>();
        int idx = raw.indexOf("\"reviews\"");
        int start = idx < 0 ? -1 : raw.indexOf('[', idx);
        int end = start < 0 ? -1 : raw.indexOf(']', start);
        if (start < 0 || end < 0) {
            throw new IllegalStateException("fixture 缺少 reviews 数组: " + path);
        }
        String arr = raw.substring(start + 1, end);
        int pos = 0;
        while (true) {
            int objStart = arr.indexOf('{', pos);
            if (objStart < 0) {
                break;
            }
            int objEnd = arr.indexOf('}', objStart);
            String obj = arr.substring(objStart + 1, objEnd);
            Map<String, String> item = new LinkedHashMap<>();
            for (String pair : splitTopLevel(obj)) {
                int colon = pair.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String key = pair.substring(0, colon).trim().replaceAll("^\"|\"$", "");
                String value = pair.substring(colon + 1).trim();
                if (value.startsWith("\"")) {
                    value = value.substring(1, value.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
                }
                item.put(key, value);
            }
            out.add(item);
            pos = objEnd + 1;
        }
        return out;
    }

    /** 逗号分隔，但尊重字符串里的逗号（正文里中文逗号多，英文逗号也会出现）。 */
    private static List<String> splitTopLevel(String obj) {
        List<String> parts = new ArrayList<>();
        boolean inString = false;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < obj.length(); i++) {
            char c = obj.charAt(i);
            if (c == '"' && (i == 0 || obj.charAt(i - 1) != '\\')) {
                inString = !inString;
            }
            if (c == ',' && !inString) {
                parts.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            parts.add(cur.toString());
        }
        return parts;
    }

    private static Path fixturePath(String[] args) {
        if (args.length > 1) {
            return Path.of(args[1]);
        }
        return Path.of("tools", "test-station", "fixtures", "reviews.json");
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = uri.getRawQuery();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void log(String message) {
        System.out.println("[test-station] " + LocalDateTime.now().format(LOG_TIME) + " " + message);
        System.out.flush();
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    static {
        // 让 locale 相关的数字格式稳定（score 等）
        Locale.setDefault(Locale.ROOT);
    }
}
