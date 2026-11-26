package com.xiaomi.eagle.test.collect;

import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.source.CollectSource;
import com.xiaomi.eagle.collect.source.CollectSourceDtos;
import com.xiaomi.eagle.collect.source.CollectSourceRepository;
import com.xiaomi.eagle.collect.source.CollectSourceResolver;
import com.xiaomi.eagle.collect.source.CollectSourceService;
import com.xiaomi.eagle.collect.source.CollectTargetGuard;
import com.xiaomi.eagle.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 采集来源：目标校验、平台解析、试抓三段的验收。
 *
 * <p>这几条断言对应三类真实事故：
 * <ul>
 *   <li>白名单只看主机不看端口 → 采集器被当成内网探测工具（127.0.0.1:3306 也放行）；</li>
 *   <li>平台解析各读一份配置 → 页面显示来源 A、定时任务实际抓 B；</li>
 *   <li>试抓把「格式变了」和「真实空页」混成一个 ok → 维护人员以为来源没问题。</li>
 * </ul>
 */
class CollectSourceTargetTest {

    private CollectV3Properties properties;
    private CollectTargetGuard guard;
    private CollectSourceRepository repository;
    private CollectSourceResolver resolver;
    private HttpServer server;
    private int serverPort;

    @BeforeEach
    void setUp() {
        properties = new CollectV3Properties();
        properties.setAllowedHosts(List.of("127.0.0.1", "localhost"));
        guard = new CollectTargetGuard(properties);
        repository = mock(CollectSourceRepository.class);
        when(repository.findByPlatformIgnoreCase(anyString())).thenReturn(Optional.empty());
        when(repository.findByCode(anyString())).thenReturn(Optional.empty());
        when(repository.save(any(CollectSource.class))).thenAnswer(inv -> inv.getArgument(0));
        resolver = new CollectSourceResolver(repository, properties, guard);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ---------------------------------------------------------- 目标校验

    @Test
    void guardRejectsProtocolHostPortAndRootPath() {
        assertTrue(guard.validate("http://127.0.0.1:18082/reviews?sku=1").getHost().equals("127.0.0.1"));

        IllegalArgumentException scheme = assertThrows(IllegalArgumentException.class,
                () -> guard.validate("ftp://127.0.0.1:18082/reviews"));
        assertTrue(scheme.getMessage().contains("http/https"), scheme.getMessage());

        IllegalArgumentException host = assertThrows(IllegalArgumentException.class,
                () -> guard.validate("http://example.com/reviews"));
        assertTrue(host.getMessage().contains("白名单"), host.getMessage());

        // 主机在白名单但端口不在：这正是「用采集器探内网」的入口
        IllegalArgumentException port = assertThrows(IllegalArgumentException.class,
                () -> guard.validate("http://127.0.0.1:3306/reviews"));
        assertTrue(port.getMessage().contains("端口"), port.getMessage());

        IllegalArgumentException root = assertThrows(IllegalArgumentException.class,
                () -> guard.validate("http://127.0.0.1:18082/"));
        assertTrue(root.getMessage().contains("路径"), root.getMessage());

        IllegalArgumentException userInfo = assertThrows(IllegalArgumentException.class,
                () -> guard.validate("http://u:p@127.0.0.1:18082/reviews"));
        assertTrue(userInfo.getMessage().contains("用户名口令"), userInfo.getMessage());
    }

    @Test
    void guardValidatesTemplateAgainstPrefixAndSku() {
        IllegalArgumentException noSku = assertThrows(IllegalArgumentException.class,
                () -> guard.validateDefinition("http://127.0.0.1:18082/reviews",
                        "http://127.0.0.1:18082/reviews?date={date}"));
        assertTrue(noSku.getMessage().contains("{sku}"), noSku.getMessage());

        IllegalArgumentException escape = assertThrows(IllegalArgumentException.class,
                () -> guard.validateDefinition("http://127.0.0.1:18082/reviews",
                        "http://127.0.0.1:9999/reviews?sku={sku}"));
        assertTrue(escape.getMessage().contains("开头"), escape.getMessage());

        // 合法模板：带 {date} 也算合法，由解析器决定业务日
        guard.validateDefinition("http://127.0.0.1:18082/reviews",
                "http://127.0.0.1:18082/reviews?sku={sku}&date={date}");
    }

    // ---------------------------------------------------------- 平台解析

    @Test
    void dbSourceWinsOverConfigAndDisabledBlocksEverything() {
        properties.setPlatformSources(List.of("TEST=test-config"));
        CollectV3Properties.SourceDefinition def = new CollectV3Properties.SourceDefinition();
        def.setSource("HTTP");
        def.setBaseUrl("http://127.0.0.1:18082/reviews");
        def.setTargetTemplate("http://127.0.0.1:18082/reviews?sku={sku}&date={date}");
        properties.getSources().put("test-config", def);

        // 没有数据库来源时走配置映射
        assertEquals("test-config", resolver.resolveForPlatform("TEST").code());

        CollectSource db = dbSource("test-station", "TEST", true);
        when(repository.findByPlatformIgnoreCase("TEST")).thenReturn(Optional.of(db));
        assertEquals("test-station", resolver.resolveForPlatform("TEST").code());
        assertFalse(resolver.resolveForPlatform("TEST").builtin());

        // 数据库来源停用 → 整条链断掉，不回落到配置来源：页面上写着停用，就不能偷偷用别的源
        db.setEnabled(false);
        assertNull(resolver.resolveForPlatform("TEST"));
        assertTrue(resolver.issueForPlatform("TEST").contains("已停用"), resolver.issueForPlatform("TEST"));
    }

    @Test
    void unresolvedPlatformGivesActionableReason() {
        assertNull(resolver.resolveForPlatform("TEST"));
        assertTrue(resolver.issueForPlatform("TEST").contains("没有绑定采集来源"));

        properties.setPlatformSources(List.of("TEST=ghost"));
        assertTrue(resolver.issueForPlatform("TEST").contains("未登记"), resolver.issueForPlatform("TEST"));
    }

    @Test
    void buildTargetFillsDateAndRejectsMissingDate() {
        CollectSourceResolver.ResolvedSource src = new CollectSourceResolver.ResolvedSource(
                "test-station", "HTTP", "http://127.0.0.1:18082/reviews",
                "http://127.0.0.1:18082/reviews?sku={sku}&date={date}", 3, false);
        assertTrue(src.needsDate());
        assertEquals("http://127.0.0.1:18082/reviews?sku=TEST-9601&date=2026-11-24",
                resolver.buildTarget(src, "TEST-9601", LocalDate.of(2026, 11, 24)));
        IllegalStateException missing = assertThrows(IllegalStateException.class,
                () -> resolver.buildTarget(src, "TEST-9601", null));
        assertTrue(missing.getMessage().contains("业务日"), missing.getMessage());
    }

    @Test
    void workerTargetResolverAcceptsDbSourceAndRejectsEscape() {
        when(repository.findByCode("test-station"))
                .thenReturn(Optional.of(dbSource("test-station", "TEST", true)));
        com.xiaomi.eagle.collect.contract.CollectTargetResolver targetResolver =
                new com.xiaomi.eagle.collect.contract.CollectTargetResolver(resolver, guard);

        var resolved = targetResolver.resolve("test-station",
                "http://127.0.0.1:18082/reviews?sku=TEST-9601&date=2026-11-24");
        assertEquals("HTTP", resolved.sourceType());

        // 同一主机、同一端口，但路径超出该来源允许前缀：员工侧也必须拦住
        IllegalArgumentException escape = assertThrows(IllegalArgumentException.class,
                () -> targetResolver.resolve("test-station", "http://127.0.0.1:18082/other?sku=1"));
        assertTrue(escape.getMessage().contains("允许范围"), escape.getMessage());

        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> targetResolver.resolve("ghost-source", "http://127.0.0.1:18082/reviews?sku=1"));
        assertTrue(unknown.getMessage().contains("未在受控配置"), unknown.getMessage());
    }

    @Test
    void toggleKeepsConfigVersionSoQueuedTasksCanTellPauseFromTargetChange() {
        CollectSource existing = dbSource("test-station", "TEST", true);
        existing.setId(1L);
        existing.setConfigVersion(1);
        when(repository.findById(1L)).thenReturn(Optional.of(existing));

        CollectSourceService service = new CollectSourceService(repository, resolver, guard, properties);
        service.toggle(1L, false, "hermes");

        assertFalse(existing.getEnabled());
        assertEquals(1, existing.getConfigVersion(), "启停不该改配置版本");
    }

    // ---------------------------------------------------------- 保存与试抓

    @Test
    void saveRejectsBadCodeAndDuplicatePlatform() {
        CollectSourceService service = new CollectSourceService(repository, resolver, guard, properties);

        BusinessException badCode = assertThrows(BusinessException.class, () -> service.save(null,
                new CollectSourceDtos.SaveRequest("bad code!", "测试站", "TEST", "HTTP",
                        "http://127.0.0.1:18082/reviews",
                        "http://127.0.0.1:18082/reviews?sku={sku}", true, null, "tester"), null));
        assertTrue(badCode.getMessage().contains("来源标识"), badCode.getMessage());

        CollectSource existing = dbSource("demo", "DEMO", true);
        existing.setId(7L);
        when(repository.findByPlatformIgnoreCase("TEST")).thenReturn(Optional.of(existing));
        BusinessException dup = assertThrows(BusinessException.class, () -> service.save(null,
                new CollectSourceDtos.SaveRequest("test-station", "测试站", "TEST", "HTTP",
                        "http://127.0.0.1:18082/reviews",
                        "http://127.0.0.1:18082/reviews?sku={sku}", true, null, "tester"), null));
        assertTrue(dup.getMessage().contains("已绑定来源"), dup.getMessage());
    }

    @Test
    void saveBumpsVersionAndKeepsCode() {
        CollectSourceService service = new CollectSourceService(repository, resolver, guard, properties);
        CollectSource existing = dbSource("test-station", "TEST", true);
        existing.setId(9L);
        existing.setConfigVersion(4);
        when(repository.findById(9L)).thenReturn(Optional.of(existing));

        CollectSourceDtos.SourceView view = service.save(9L, new CollectSourceDtos.SaveRequest(
                "ignored-code", "测试站", "TEST", "HTTP",
                "http://127.0.0.1:18082/reviews",
                "http://127.0.0.1:18082/reviews?sku={sku}&date={date}", false, "改地址", "tester"), null);

        assertEquals("test-station", view.code(), "来源标识不允许改：历史批次靠它对账");
        assertEquals(5, view.configVersion());
        assertFalse(view.enabled());
    }

    @Test
    void probeDistinguishesFormatChangeEmptyPageAndSuccess() throws Exception {
        startServerWith("/reviews", exchange -> {
            String q = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
            String body;
            if (q.contains("sku=BAD-JSON")) {
                body = "{not-json";
            } else if (q.contains("sku=EMPTY")) {
                body = "{\"data\":{\"sku\":\"EMPTY\",\"reviews\":[]}}";
            } else {
                body = "{\"data\":{\"sku\":\"TEST-9601\",\"reviews\":["
                        + "{\"id\":\"r1\",\"content\":\"瓶口漏液\",\"publishTime\":\"2026-11-24 10:30:00\",\"score\":1},"
                        + "{\"id\":\"r2\",\"content\":\"回购\",\"publishTime\":\"2026-11-24 11:00:00\",\"score\":5}]}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        properties.setAllowedPorts(List.of(serverPort));
        CollectSourceService service = new CollectSourceService(repository, resolver, guard, properties);
        String template = "http://127.0.0.1:" + serverPort + "/reviews?sku={sku}&date={date}";

        CollectSourceDtos.ProbeResult ok = service.probe(new CollectSourceDtos.ProbeRequest(null,
                "probe", "TEST", "HTTP", "http://127.0.0.1:" + serverPort + "/reviews", template,
                "TEST-9601", "2026-11-24"));
        assertTrue(ok.ok());
        assertEquals(2, ok.totalItems());
        assertEquals("瓶口漏液", ok.items().get(0).content());
        assertEquals(1, ok.items().get(0).score());

        CollectSourceDtos.ProbeResult empty = service.probe(new CollectSourceDtos.ProbeRequest(null,
                "probe", "TEST", "HTTP", "http://127.0.0.1:" + serverPort + "/reviews", template,
                "EMPTY", "2026-11-24"));
        assertTrue(empty.ok());
        assertTrue(empty.emptyPage(), "空页是正式行为，不能当失败");

        CollectSourceDtos.ProbeResult broken = service.probe(new CollectSourceDtos.ProbeRequest(null,
                "probe", "TEST", "HTTP", "http://127.0.0.1:" + serverPort + "/reviews", template,
                "BAD-JSON", "2026-11-24"));
        assertFalse(broken.ok());
        assertEquals("SOURCE_FORMAT_CHANGED", broken.errorCode());
    }

    @Test
    void probeRejectsTargetOutsideWhitelist() {
        CollectSourceService service = new CollectSourceService(repository, resolver, guard, properties);
        CollectSourceDtos.ProbeResult rejected = service.probe(new CollectSourceDtos.ProbeRequest(null,
                "probe", "TEST", "HTTP", "http://10.0.0.9/reviews",
                "http://10.0.0.9/reviews?sku={sku}", "TEST-9601", "2026-11-24"));
        assertFalse(rejected.ok());
        assertEquals("TARGET_REJECTED", rejected.errorCode());
        assertTrue(rejected.message().contains("白名单"), rejected.message());
    }

    // ---------------------------------------------------------- helpers

    private CollectSource dbSource(String code, String platform, boolean enabled) {
        CollectSource s = new CollectSource();
        s.setCode(code);
        s.setName(code);
        s.setPlatform(platform);
        s.setSourceType(CollectSource.TYPE_HTTP);
        s.setBaseUrl("http://127.0.0.1:18082/reviews");
        s.setTargetTemplate("http://127.0.0.1:18082/reviews?sku={sku}&date={date}");
        s.setEnabled(enabled);
        s.setConfigVersion(2);
        return s;
    }

    private void startServerWith(String path, com.sun.net.httpserver.HttpHandler handler) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverPort = server.getAddress().getPort();
        server.createContext(path, handler);
        server.start();
    }
}
