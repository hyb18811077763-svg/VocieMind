package com.xiaomi.eagle.test.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.report.ProdReadinessService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ③ 生产就绪：Spark / NLP / ES 三段探测。
 *
 * <p>用本地 HTTP 桩模拟上游：单环节缺失就停在那一段，补齐才取数；
 * 探测失败按「未就绪」处理而不是判任务失败。
 */
class ProdReadinessServiceTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 13);

    private HttpServer server;
    private String sparkBody = "{\"finished\":true,\"watermark\":\"2026-11-13T23:00:00\",\"count\":180,\"batchId\":\"spark-113\"}";
    private String nlpBody = "{\"reviewDone\":true,\"lowConfidencePending\":0}";
    private String esBody = "{\"queryable\":true,\"watermark\":\"2026-11-13T23:59:59\",\"count\":180,\"indexVersion\":\"es-v7\"}";
    private int sparkStatus = 200;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/spark", exchange -> respond(exchange, sparkStatus, sparkBody));
        server.createContext("/nlp", exchange -> respond(exchange, 200, nlpBody));
        server.createContext("/es", exchange -> respond(exchange, 200, esBody));
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private ProdReadinessService service() {
        ReportProperties properties = new ReportProperties();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        properties.setUpstreamSparkUrl(base + "/spark");
        properties.setUpstreamNlpUrl(base + "/nlp");
        properties.setUpstreamEsUrl(base + "/es");
        properties.setUpstreamTimeoutMs(1500L);
        // ES 读取未开启时生产就绪只看三段上游；索引凭据的用例在 EsReadinessGateTest 覆盖
        return new ProdReadinessService(properties, new ObjectMapper(),
                new com.xiaomi.eagle.search.es.EsProperties(), noSync());
    }

    private static org.springframework.beans.factory.ObjectProvider<
            com.xiaomi.eagle.search.sync.ReviewSyncService> noSync() {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public com.xiaomi.eagle.search.sync.ReviewSyncService getObject() {
                throw new org.springframework.beans.factory.NoSuchBeanDefinitionException("no sync");
            }

            @Override
            public com.xiaomi.eagle.search.sync.ReviewSyncService getObject(Object... args) {
                return getObject();
            }

            @Override
            public com.xiaomi.eagle.search.sync.ReviewSyncService getIfAvailable() {
                return null;
            }

            @Override
            public com.xiaomi.eagle.search.sync.ReviewSyncService getIfUnique() {
                return null;
            }
        };
    }

    private ReportModels.ReportScope scope() {
        return ReportModels.ReportScope.of(ReportModels.DAILY, BIZ_DATE, "美妆", false, null);
    }

    @Test
    void readyWhenAllThreeUpstreamsCoverTargetDate() {
        ReportModels.Readiness readiness = service().check(scope());

        assertTrue(readiness.ready(), readiness.note());
        assertEquals(180L, readiness.credential().dataCount());
        assertEquals("COVERED", readiness.credential().coveredWindows().get("current"));
        assertTrue(readiness.credential().dataVersion().contains("es-v7"));
        assertTrue(readiness.credential().dataVersion().contains("spark-113"));
    }

    @Test
    void blocksOnSparkWhenBatchNotFinished() {
        sparkBody = "{\"finished\":false,\"reason\":\"批次还在跑\"}";

        ReportModels.Readiness readiness = service().check(scope());
        assertFalse(readiness.ready());
        assertEquals("SPARK_WATERMARK", readiness.blocking());
        assertTrue(readiness.note().contains("批次还在跑"));
    }

    @Test
    void blocksOnSparkWhenProbeFails() {
        sparkStatus = 503;

        ReportModels.Readiness readiness = service().check(scope());
        assertFalse(readiness.ready());
        assertEquals("SPARK_WATERMARK", readiness.blocking());
        assertTrue(readiness.note().contains("探针不可用"));
    }

    @Test
    void blocksOnNlpWhileLowConfidencePending() {
        nlpBody = "{\"reviewDone\":false,\"lowConfidencePending\":7}";

        ReportModels.Readiness readiness = service().check(scope());
        assertFalse(readiness.ready());
        assertEquals("NLP_REVIEW", readiness.blocking());
    }

    @Test
    void blocksOnEsWhenIndexNotQueryable() {
        esBody = "{\"queryable\":false,\"reason\":\"索引重建中\"}";

        ReportModels.Readiness readiness = service().check(scope());
        assertFalse(readiness.ready());
        assertEquals("ES_WATERMARK", readiness.blocking());
        assertTrue(readiness.note().contains("索引重建中"));
    }

    @Test
    void blocksOnEsWhenWatermarkLagsTargetDate() {
        esBody = "{\"queryable\":true,\"watermark\":\"2026-11-12T23:59:59\",\"count\":0}";

        ReportModels.Readiness readiness = service().check(scope());
        assertFalse(readiness.ready());
        assertEquals("ES_WATERMARK", readiness.blocking());
        assertNotNull(readiness.note());
        assertTrue(readiness.note().contains("2026-11-12"));
    }
}
