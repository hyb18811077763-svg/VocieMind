package com.xiaomi.eagle.collect.source;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * 采集目标校验：保存来源、试抓、提交任务三处共用同一份规则。
 *
 * <p>为什么必须共用：只要有一处放松，「页面上保存不进去的地址」就能通过直接调接口提交批次跑出去。
 * 校验只有一份实现，才有「页面能存 = 采集能跑」这个等价关系。
 *
 * <p>规则（顺序固定，先便宜后昂贵）：
 * <ol>
 *   <li>只允许 http/https，不接受 file/jar/ftp 等；</li>
 *   <li>不允许带 userInfo（{@code http://user:pass@host} 会泄露凭据进日志）；</li>
 *   <li>主机必须在 {@code allowed-hosts} 白名单里（大小写不敏感）；</li>
 *   <li>端口必须在 {@code allowed-ports} 里——只限主机不够，127.0.0.1:3306 也在白名单主机上；</li>
 *   <li>路径不能为空（{@code http://host} 这种「整个站点」不是受控来源）；</li>
 *   <li>查询串里不允许出现换行/回车，避免请求头注入。</li>
 * </ol>
 */
@Component
@RequiredArgsConstructor
public class CollectTargetGuard {

    private final CollectV3Properties properties;

    /** 校验一个已经拼好的目标地址；不合法直接抛 {@link IllegalArgumentException}，消息是给人看的。 */
    public URI validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("目标地址不能为空");
        }
        if (rawUrl.contains("\n") || rawUrl.contains("\r")) {
            throw new IllegalArgumentException("目标地址包含换行符，拒绝请求头注入");
        }
        String url = URLDecoder.decode(rawUrl.trim(), StandardCharsets.UTF_8);
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            throw new IllegalArgumentException("目标地址不合法: " + rawUrl);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("目标只允许 http/https: " + url);
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("目标地址不允许携带用户名口令: " + url);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("目标地址缺少主机: " + url);
        }
        final String hostKey = host.toLowerCase(Locale.ROOT);
        List<String> hosts = properties.getAllowedHosts();
        boolean hostAllowed = hosts != null && hosts.stream()
                .filter(h -> h != null && !h.isBlank())
                .anyMatch(h -> h.trim().toLowerCase(Locale.ROOT).equals(hostKey));
        if (!hostAllowed) {
            throw new IllegalArgumentException("目标主机不在白名单: " + host);
        }
        int port = uri.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
        List<Integer> ports = properties.getAllowedPorts();
        boolean portAllowed = ports != null && ports.contains(port);
        if (!portAllowed) {
            throw new IllegalArgumentException("目标端口不在白名单: " + port + "（允许 " + ports + "）");
        }
        String path = uri.getPath();
        if (path == null || path.isBlank() || "/".equals(path)) {
            throw new IllegalArgumentException("目标地址必须带具体接口路径，不能只填站点根: " + url);
        }
        return uri;
    }

    /** 来源落库前的整体校验：baseUrl 合法、模板以 baseUrl 开头、模板含 {sku}。 */
    public void validateDefinition(String baseUrl, String targetTemplate) {
        URI base = validate(baseUrl);
        if (targetTemplate == null || targetTemplate.isBlank()) {
            throw new IllegalArgumentException("目标模板不能为空");
        }
        if (!targetTemplate.contains("{sku}")) {
            throw new IllegalArgumentException("目标模板必须包含 {sku}，否则同一来源无法按商品取数");
        }
        String baseText = baseUrl.trim();
        if (!targetTemplate.startsWith(baseText)) {
            throw new IllegalArgumentException("目标模板必须以允许前缀开头: " + baseText);
        }
        // 模板本身不能把地址带出白名单：把占位符替换成样例值后再验一次
        String sample = targetTemplate.replace("{sku}", "SAMPLE").replace("{date}", "2026-01-01");
        validate(sample);
    }
}
