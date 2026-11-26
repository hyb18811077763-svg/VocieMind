package com.xiaomi.eagle.test.collect;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.micrawler.CollectSourceException;
import com.xiaomi.eagle.collect.micrawler.CollectedResult;
import com.xiaomi.eagle.collect.micrawler.WebMagicSourceCollector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 员工侧真实下载与解析：用本机可控 HTTP 服务验证正常解析、条数上限、
 * 格式变化识别与超时识别（不打外网，结果可复现）。
 */
class WebMagicSourceCollectorTest {

    private HttpServer server;
    private String base;
    private WebMagicSourceCollector collector;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/ok", ex -> respond(ex, 200,
                "{\"code\":0,\"data\":{\"sku\":\"1001\",\"title\":\"样本\",\"reviews\":["
                        + "{\"id\":\"c1\",\"content\":\"很好\",\"score\":5,\"publishTime\":\"2026-11-20 10:00:00\"},"
                        + "{\"id\":\"c2\",\"content\":\"一般\",\"score\":3,\"publishTime\":\"2026-11-20 11:00:00\"},"
                        + "{\"id\":\"c3\",\"content\":\"差\",\"score\":1,\"publishTime\":\"2026-11-20 12:00:00\"}]}}"));
        server.createContext("/broken", ex -> respond(ex, 200, "{\"data\":{\"reviews\":[{\"id\""));
        server.createContext("/slow", ex -> {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 200, "{\"data\":{\"reviews\":[]}}");
        });
        server.start();

        CollectV3Properties properties = new CollectV3Properties();
        properties.getHttp().setConnectTimeoutMs(500);
        properties.getHttp().setReadTimeoutMs(800);
        properties.getHttp().setMaxPages(2);
        collector = new WebMagicSourceCollector(properties);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void parsesControlledJsonAndRespectsMaxItems() {
        CollectedResult result = collector.collect(base + "/ok", 2, 2);
        assertEquals("1001", result.sourceProductId());
        assertEquals("样本", result.title());
        assertEquals(2, result.comments().size(), "条数上限要生效");
        assertTrue(result.truncated());
        assertEquals("c1", result.comments().get(0).sourceCommentId());
        assertEquals(5, result.comments().get(0).score());
    }

    @Test
    void formatChangeIsReportedWithDedicatedCode() {
        CollectSourceException e = assertThrows(CollectSourceException.class,
                () -> collector.collect(base + "/broken", 10, 1));
        assertEquals("SOURCE_FORMAT_CHANGED", e.code());
    }

    @Test
    void timeoutIsReportedAsUnreachable() {
        CollectSourceException e = assertThrows(CollectSourceException.class,
                () -> collector.collect(base + "/slow", 10, 1));
        assertEquals("SOURCE_UNREACHABLE", e.code());
    }

    @Test
    void pageParamIsReplacedNotDuplicated() {
        assertEquals("http://x/reviews?sku=1&page=2", WebMagicSourceCollector.withPage(
                "http://x/reviews?sku=1&page=1", 2));
        assertEquals("http://x/reviews?page=3", WebMagicSourceCollector.withPage("http://x/reviews", 3));
    }

    private static void respond(HttpExchange ex, int code, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
