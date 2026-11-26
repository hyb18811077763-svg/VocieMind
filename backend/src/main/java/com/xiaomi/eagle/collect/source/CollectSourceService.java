package com.xiaomi.eagle.collect.source;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.micrawler.WebMagicSourceCollector;
import com.xiaomi.eagle.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import us.codecraft.webmagic.selector.JsonPathSelector;

import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 采集来源维护 + 试抓。
 *
 * <p>三件事必须是同一份校验：保存来源、试抓、提交采集任务。校验只有 {@link CollectTargetGuard} 一份，
 * 这里只负责「把表单拼成目标地址」再交给它。
 *
 * <p>试抓为什么单独发请求，而不是调用 {@code WebMagicSourceCollector.collect}：
 * 试抓要回答的是「通不通、格式对不对、重定向去哪」，需要 HTTP 状态码、耗时、Location；
 * 而 {@code collect()} 只返回解析后的记录。复用它会为了拿状态码再发一次请求，测试站日志里会出现
 * 两行 {@code page=1}，验收时没法解释。解析路径统一引用
 * {@link WebMagicSourceCollector#REVIEWS_PATH}，保证与正式采集解析同一字段。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectSourceService {

    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_\\-]{2,40}");
    private static final List<String> TYPES = List.of(CollectSource.TYPE_HTTP, CollectSource.TYPE_MOCK);
    /** 试抓最多看几条：够核对字段即可，不是把第一页全拉回来。 */
    private static final int PROBE_ITEMS = 3;

    private final CollectSourceRepository repository;
    private final CollectSourceResolver resolver;
    private final CollectTargetGuard guard;
    private final CollectV3Properties properties;

    private final ObjectMapper mapper = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** 最近一次试抓结果：只在内存里，重启即清；不落库是因为它随时会过期，存下来反而误导。 */
    private final Map<String, CollectSourceDtos.ProbeResult> lastProbeByCode = new ConcurrentHashMap<>();

    // ------------------------------------------------------------ 查询

    @Transactional(readOnly = true)
    public List<CollectSourceDtos.SourceView> list() {
        List<CollectSourceDtos.SourceView> views = new ArrayList<>();
        Map<String, CollectSource> dbByPlatform = new LinkedHashMap<>();
        for (CollectSource s : repository.findAllByOrderByPlatformAscCodeAsc()) {
            dbByPlatform.put(s.getPlatform().toUpperCase(Locale.ROOT), s);
            views.add(toView(s));
        }
        // 配置来源：只读展示。平台取 platform-sources 的反向映射；没映射时用来源名当平台。
        Map<String, String> mapping = properties.platformSourceMap();
        Map<String, String> platformBySource = new LinkedHashMap<>();
        mapping.forEach((platform, source) -> platformBySource.putIfAbsent(source, platform));
        properties.getSources().forEach((name, def) -> {
            String platform = platformBySource.getOrDefault(name, name).toUpperCase(Locale.ROOT);
            if (dbByPlatform.containsKey(platform)) {
                // 数据库来源优先：同一平台两行都显示会让人以为两个都能用
                return;
            }
            CollectSourceResolver.ResolvedSource resolved = resolver.byCode(name);
            boolean effective = resolved != null && resolved.code().equals(
                    effectiveCode(platform));
            views.add(new CollectSourceDtos.SourceView(null, name, name, platform,
                    def.getSource() == null ? "HTTP" : def.getSource().toUpperCase(Locale.ROOT),
                    def.getBaseUrl(), def.getTargetTemplate(), true, true, 0, "配置文件", null,
                    effective, resolver.issueForPlatform(platform), lastProbeByCode.get(name)));
        });
        return views;
    }

    public CollectSourceDtos.SourceView get(Long id) {
        return toView(repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "来源不存在: " + id)));
    }

    private String effectiveCode(String platform) {
        CollectSourceResolver.ResolvedSource effective = resolver.resolveForPlatform(platform);
        return effective == null ? null : effective.code();
    }

    private CollectSourceDtos.SourceView toView(CollectSource s) {
        String platform = s.getPlatform().toUpperCase(Locale.ROOT);
        String effective = effectiveCode(platform);
        String issue = Boolean.TRUE.equals(s.getEnabled()) ? null
                : "来源已停用：绑定该平台的采集计划将拒绝提交";
        return new CollectSourceDtos.SourceView(s.getId(), s.getCode(), s.getName(), platform,
                s.getSourceType(), s.getBaseUrl(), s.getTargetTemplate(), Boolean.TRUE.equals(s.getEnabled()),
                false, s.getConfigVersion() == null ? 0 : s.getConfigVersion(), s.getUpdatedBy(),
                s.getUpdatedAt(), s.getCode().equals(effective), issue, lastProbeByCode.get(s.getCode()));
    }

    // ------------------------------------------------------------ 保存 / 启停

    @Transactional
    public CollectSourceDtos.SourceView save(Long id, CollectSourceDtos.SaveRequest req, String operatorHeader) {
        if (req == null) {
            throw new BusinessException(400, "请求体不能为空");
        }
        String operator = firstNonBlank(req.operator(), operatorHeader, "unknown");
        String platform = requireText(req.platform(), "平台").toUpperCase(Locale.ROOT);
        String name = requireText(req.name(), "显示名");
        String type = (req.sourceType() == null || req.sourceType().isBlank()
                ? CollectSource.TYPE_HTTP : req.sourceType().trim().toUpperCase(Locale.ROOT));
        if (!TYPES.contains(type)) {
            throw new BusinessException(400, "来源类型只支持 " + TYPES);
        }
        String baseUrl = requireText(req.baseUrl(), "接口地址 / 允许前缀");
        String template = requireText(req.targetTemplate(), "目标 URL 模板");
        guard.validateDefinition(baseUrl, template);

        CollectSource entity = id == null ? new CollectSource() : repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "来源不存在: " + id));
        String code = id == null ? requireText(req.code(), "稳定来源标识") : entity.getCode();
        if (!CODE.matcher(code).matches()) {
            throw new BusinessException(400, "稳定来源标识只允许字母、数字、下划线和短横线，长度 2~40: " + code);
        }
        if (id == null) {
            repository.findByCode(code).ifPresent(existing -> {
                throw new BusinessException(400, "来源标识已存在: " + code);
            });
        }
        repository.findByPlatformIgnoreCase(platform).ifPresent(existing -> {
            if (id == null || !existing.getId().equals(id)) {
                throw new BusinessException(400, "平台「" + platform + "」已绑定来源「"
                        + existing.getCode() + "」，请先解绑或改绑；同一平台只允许一个来源");
            }
        });

        entity.setCode(code);
        entity.setName(name);
        entity.setPlatform(platform);
        entity.setSourceType(type);
        entity.setBaseUrl(baseUrl.trim());
        entity.setTargetTemplate(template.trim());
        entity.setEnabled(req.enabled() == null ? Boolean.TRUE : req.enabled());
        entity.setUpdatedBy(operator);
        entity.setNote(req.note());
        entity.setUpdatedAt(LocalDateTime.now());
        if (id == null) {
            entity.setCreatedAt(LocalDateTime.now());
            entity.setConfigVersion(1);
        } else {
            entity.setConfigVersion((entity.getConfigVersion() == null ? 0 : entity.getConfigVersion()) + 1);
        }
        CollectSource saved = repository.save(entity);
        log.info("采集来源已保存: code={} platform={} version={} by={}",
                saved.getCode(), saved.getPlatform(), saved.getConfigVersion(), operator);
        return toView(saved);
    }

    @Transactional
    public CollectSourceDtos.SourceView toggle(Long id, Boolean enabled, String operator) {
        CollectSource entity = repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "来源不存在: " + id));
        entity.setEnabled(enabled != null && enabled);
        entity.setUpdatedBy(firstNonBlank(operator, "unknown"));
        entity.setUpdatedAt(LocalDateTime.now());
        // 启停不动 configVersion：版本是「目标模板那套配置」的凭据，只有改目标/模板/平台才递增。
        // 把启停也算进去，已排队任务就分不清「目标真的变了」和「只是临时暂停过」。
        CollectSource saved = repository.save(entity);
        log.info("采集来源{}: code={} by={}", saved.getEnabled() ? "启用" : "停用", saved.getCode(), operator);
        return toView(saved);
    }

    // ------------------------------------------------------------ 试抓

    /**
     * 试抓一页：只读第一页、最多 3 条，不建批次、不写 Hive、不发 NLP。
     *
     * <p>可以试未保存的表单（id 为空时用请求里的字段），这样维护人员不用先存一个半成品配置。
     */
    public CollectSourceDtos.ProbeResult probe(CollectSourceDtos.ProbeRequest req) {
        if (req == null) {
            throw new BusinessException(400, "请求体不能为空");
        }
        String code;
        String baseUrl;
        String template;
        if (req.id() != null) {
            CollectSource entity = repository.findById(req.id())
                    .orElseThrow(() -> new BusinessException(404, "来源不存在: " + req.id()));
            code = entity.getCode();
            baseUrl = entity.getBaseUrl();
            template = entity.getTargetTemplate();
        } else {
            code = req.code() == null || req.code().isBlank() ? "unsaved" : req.code().trim();
            baseUrl = req.baseUrl();
            template = req.targetTemplate();
            try {
                guard.validateDefinition(baseUrl, template);
            } catch (IllegalArgumentException e) {
                // 还没保存的表单也要给结构化原因：页面要显示「为什么不能抓」，不是抛 400 让人猜
                CollectSourceDtos.ProbeResult rejected = CollectSourceDtos.ProbeResult.failure(
                        0, template, "TARGET_REJECTED", e.getMessage());
                lastProbeByCode.put(code, rejected);
                return rejected;
            }
        }
        String sku = firstNonBlank(req.sku(), "TEST-9601");
        String date = firstNonBlank(req.date(), LocalDate.now().toString());
        String url = template.replace("{sku}", sku).replace("{date}", date);
        URI uri;
        try {
            uri = guard.validate(url);
        } catch (IllegalArgumentException e) {
            CollectSourceDtos.ProbeResult result = CollectSourceDtos.ProbeResult.failure(
                    0, url, "TARGET_REJECTED", e.getMessage());
            lastProbeByCode.put(code, result);
            return result;
        }

        long start = System.nanoTime();
        int connectTimeout = properties.getHttp().getConnectTimeoutMs();
        int readTimeout = Math.max(properties.getHttp().getReadTimeoutMs(), 1000);
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(connectTimeout)
                .setConnectionRequestTimeout(connectTimeout)
                .setSocketTimeout(readTimeout)
                // 试抓不跟随重定向：跳到白名单外的主机等于绕过校验，直接拒绝更安全
                .setRedirectsEnabled(false)
                .build();
        try (CloseableHttpClient client = HttpClients.custom().setDefaultRequestConfig(config).build()) {
            HttpGet get = new HttpGet(uri);
            get.setHeader("Accept", "application/json");
            get.setHeader("User-Agent", "VoiceMind-Collector/3 probe");
            try (CloseableHttpResponse response = client.execute(get)) {
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                int status = response.getStatusLine().getStatusCode();
                if (status >= 300 && status < 400) {
                    String location = response.getFirstHeader("Location") == null ? ""
                            : response.getFirstHeader("Location").getValue();
                    CollectSourceDtos.ProbeResult result = CollectSourceDtos.ProbeResult.failure(elapsed,
                            url, "REDIRECT_NOT_ALLOWED",
                            "来源返回重定向 " + status + " → " + location + "：试抓不跟随重定向，请直接配置最终地址");
                    lastProbeByCode.put(code, result);
                    return result;
                }
                if (status >= 400) {
                    CollectSourceDtos.ProbeResult result = CollectSourceDtos.ProbeResult.failure(elapsed,
                            url, "SOURCE_HTTP_ERROR", "来源返回 HTTP " + status);
                    lastProbeByCode.put(code, result);
                    return result;
                }
                String body = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), "UTF-8");
                CollectSourceDtos.ProbeResult parsed = parse(code, url, status, elapsed, body);
                lastProbeByCode.put(code, parsed);
                return parsed;
            }
        } catch (java.net.SocketTimeoutException e) {
            CollectSourceDtos.ProbeResult result = CollectSourceDtos.ProbeResult.failure(
                    (System.nanoTime() - start) / 1_000_000, url, "SOURCE_TIMEOUT",
                    "请求超时（连接 " + connectTimeout + "ms / 读取 " + readTimeout + "ms）：" + e.getMessage());
            lastProbeByCode.put(code, result);
            return result;
        } catch (Exception e) {
            CollectSourceDtos.ProbeResult result = CollectSourceDtos.ProbeResult.failure(
                    (System.nanoTime() - start) / 1_000_000, url, "SOURCE_UNREACHABLE",
                    "来源不可达：" + e.getMessage());
            lastProbeByCode.put(code, result);
            return result;
        }
    }

    /** 解析一页：与正式采集共用 {@link WebMagicSourceCollector#REVIEWS_PATH}。 */
    private CollectSourceDtos.ProbeResult parse(String code, String url, int status, long elapsed, String body) {
        if (body == null || body.isBlank()) {
            return CollectSourceDtos.ProbeResult.failure(elapsed, url, "SOURCE_EMPTY_BODY", "响应为空");
        }
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (Exception e) {
            return CollectSourceDtos.ProbeResult.failure(elapsed, url, "SOURCE_FORMAT_CHANGED",
                    "响应不是合法 JSON：" + e.getMessage());
        }
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull()) {
            return CollectSourceDtos.ProbeResult.failure(elapsed, url, "SOURCE_FORMAT_CHANGED",
                    "响应缺少 data 节点，与采集契约不一致");
        }
        List<String> nodes;
        try {
            nodes = new JsonPathSelector(WebMagicSourceCollector.REVIEWS_PATH).selectList(body);
        } catch (Exception e) {
            return CollectSourceDtos.ProbeResult.failure(elapsed, url, "SOURCE_FORMAT_CHANGED",
                    "评论列表路径解析失败：" + e.getMessage());
        }
        List<CollectSourceDtos.ProbeItem> items = new ArrayList<>();
        if (nodes != null) {
            for (String node : nodes) {
                if (items.size() >= PROBE_ITEMS) {
                    break;
                }
                try {
                    JsonNode item = mapper.readTree(node);
                    items.add(new CollectSourceDtos.ProbeItem(
                            text(item, "id"), text(item, "content"), text(item, "publishTime"),
                            item.hasNonNull("score") ? item.get("score").asInt() : null));
                } catch (Exception e) {
                    log.warn("试抓单条解析失败，跳过: {}", e.getMessage());
                }
            }
        }
        boolean empty = items.isEmpty();
        String message = empty
                ? "响应格式正确，但这一页没有评论（空页）：确认日期/商品参数是否命中数据"
                : "响应格式正确，共取到 " + items.size() + " 条样例";
        return new CollectSourceDtos.ProbeResult(true, status, elapsed, url, 1, items.size(), items,
                empty, null, message, LocalDateTime.now());
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    private static String requireText(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(400, label + "不能为空");
        }
        return value.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
