package com.xiaomi.eagle.collect.micrawler;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.protocol.HttpClientContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import us.codecraft.webmagic.Page;
import us.codecraft.webmagic.Request;
import us.codecraft.webmagic.Site;
import us.codecraft.webmagic.downloader.HttpClientDownloader;
import us.codecraft.webmagic.downloader.HttpClientRequestContext;
import us.codecraft.webmagic.downloader.HttpUriRequestConverter;
import us.codecraft.webmagic.selector.JsonPathSelector;

import java.util.ArrayList;
import java.util.List;

/**
 * WebMagic 适配器：只负责「按受控目标下载 + 解析成原始记录」。
 *
 * <p>约定：
 * <ul>
 *   <li>连接超时与读超时分设：连接超时通过自定义 RequestConfig 注入，读超时走 Site.timeOut；</li>
 *   <li>页数与条数双上限：任意一个到顶就停，不无限翻页；</li>
 *   <li>把来源格式变化、不可达、HTTP 错误分成不同原因码，便于验收时区分。</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class WebMagicSourceCollector implements SourceCollector {

    /** 评论列表的 JSONPath；试抓（CollectSourceService）也引用它，改契约时只改这里。 */
    public static final String REVIEWS_PATH = "$.data.reviews[*]";

    private final CollectV3Properties properties;
    private final ObjectMapper mapper = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final HttpClientDownloader downloader;

    public WebMagicSourceCollector(CollectV3Properties properties) {
        this.properties = properties;
        this.downloader = new HttpClientDownloader();
        final int connectTimeout = properties.getHttp().getConnectTimeoutMs();
        // WebMagic 默认让连接/读/池等待共用一个超时；这里把连接超时单独压低，读超时交给 Site
        this.downloader.setHttpUriRequestConverter(new HttpUriRequestConverter() {
            @Override
            public HttpClientRequestContext convert(Request request, Site site,
                                                    us.codecraft.webmagic.proxy.Proxy proxy) {
                HttpClientRequestContext ctx = super.convert(request, site, proxy);
                HttpClientContext context = ctx.getHttpClientContext();
                RequestConfig base = context.getRequestConfig();
                context.setRequestConfig(RequestConfig.copy(base)
                        .setConnectTimeout(connectTimeout)
                        .setConnectionRequestTimeout(connectTimeout)
                        .build());
                return ctx;
            }
        });
    }

    @Override
    public CollectedResult collect(String url, int maxItems, int maxPages) {
        Site site = Site.me()
                .setCharset("UTF-8")
                .setTimeOut(Math.max(properties.getHttp().getReadTimeoutMs(), 1000))
                .setRetryTimes(0)
                .setSleepTime(0)
                .setCycleRetryTimes(0)
                .addHeader("Accept", "application/json")
                .setUserAgent("VoiceMind-Collector/3");

        String productId = null;
        String title = null;
        List<CollectResultMessage.ResultComment> comments = new ArrayList<>();
        int pages = 0;
        boolean truncated = false;

        for (int page = 1; page <= Math.max(maxPages, 1); page++) {
            String pageUrl = withPage(url, page);
            Page downloaded;
            try {
                downloaded = downloader.download(new Request(pageUrl), taskOf(site));
            } catch (Exception e) {
                throw new CollectSourceException("SOURCE_UNREACHABLE", "请求失败: " + e.getMessage());
            }
            if (downloaded == null || downloaded.getRawText() == null || downloaded.getRawText().isBlank()) {
                throw new CollectSourceException("SOURCE_UNREACHABLE",
                        "无响应或响应为空（超时/连接失败）: " + pageUrl);
            }
            int status = downloaded.getStatusCode();
            if (status >= 400) {
                throw new CollectSourceException("SOURCE_HTTP_ERROR", "来源返回 HTTP " + status + ": " + pageUrl);
            }
            pages++;
            String raw = downloaded.getRawText();

            JsonNode root;
            try {
                root = mapper.readTree(raw);
            } catch (Exception e) {
                throw new CollectSourceException("SOURCE_FORMAT_CHANGED",
                        "响应不是合法 JSON，来源格式可能已变化: " + e.getMessage());
            }
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                throw new CollectSourceException("SOURCE_FORMAT_CHANGED", "响应缺少 data 节点，来源契约已变化");
            }
            if (productId == null) {
                productId = text(data, "sku");
                title = text(data, "title");
            }

            List<String> nodes;
            try {
                nodes = new JsonPathSelector(REVIEWS_PATH).selectList(raw);
            } catch (Exception e) {
                throw new CollectSourceException("SOURCE_FORMAT_CHANGED",
                        "评论列表路径解析失败: " + e.getMessage());
            }
            if (nodes == null || nodes.isEmpty()) {
                break;
            }
            for (String node : nodes) {
                if (comments.size() >= maxItems) {
                    truncated = true;
                    break;
                }
                try {
                    JsonNode item = mapper.readTree(node);
                    comments.add(new CollectResultMessage.ResultComment(
                            text(item, "id"),
                            text(item, "content"),
                            text(item, "publishTime"),
                            item.hasNonNull("score") ? item.get("score").asInt() : null));
                } catch (Exception e) {
                    log.warn("单条评论解析失败，跳过: {}", e.getMessage());
                }
            }
            if (truncated) {
                break;
            }
        }
        return new CollectedResult(productId, title, "{\"source\":\"webmagic\",\"target\":\"" + url + "\"}",
                comments, pages, truncated);
    }

    /** WebMagic 的 download 需要一个 Task（Spider 的实现）；这里只需要它带的 Site。 */
    private static us.codecraft.webmagic.Task taskOf(Site site) {
        return new us.codecraft.webmagic.Task() {
            @Override
            public String getUUID() {
                return "voicemind-collector";
            }

            @Override
            public Site getSite() {
                return site;
            }
        };
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    /** 翻页：已有 page 参数就替换，没有就追加。 */
    public static String withPage(String url, int page) {
        if (url.matches(".*[?&]page=\\d+.*")) {
            return url.replaceAll("([?&])page=\\d+", "$1page=" + page);
        }
        return url + (url.contains("?") ? "&" : "?") + "page=" + page;
    }
}
