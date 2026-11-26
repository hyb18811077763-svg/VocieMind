package com.xiaomi.eagle.nlp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 百度通用 NLP 的官方 HTTP 实现，只有 {@code eagle.nlp.baidu.enabled=true} 时才装配。
 *
 * <p>百度情感口径：0 负向 / 1 中性 / 2 正向；本项目口径：-1 / 0 / 1。
 * 转换只在这一处做，避免下游到处出现两套枚举。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "eagle.nlp.baidu.enabled", havingValue = "true")
public class BaiduHttpNlpClient implements BaiduNlpPort {

    private final NlpProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();

    private String token;
    private long tokenExpireAt;

    public BaiduHttpNlpClient(NlpProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean configured() {
        NlpProperties.Baidu cfg = properties.getBaidu();
        return cfg.isEnabled() && StringUtils.hasText(cfg.getApiKey()) && StringUtils.hasText(cfg.getSecretKey());
    }

    @Override
    public BaiduJudgement analyze(String content) {
        if (!configured()) {
            throw new NotConfigured("百度 NLP 未配置：检查 eagle.nlp.baidu.enabled 与 api-key/secret-key");
        }
        JsonNode sentiment = post("/rpc/2.0/nlp/v1/sentiment_classify", content, false);
        JsonNode item = sentiment.path("items").path(0);
        if (!item.path("sentiment").isIntegralNumber() || !item.path("confidence").isNumber()) {
            throw new Technical("百度情感接口返回结构不符");
        }
        int rawSentiment = item.path("sentiment").asInt();
        if (rawSentiment < 0 || rawSentiment > 2) {
            throw new Technical("百度情感枚举无效");
        }
        int mapped = rawSentiment == 2 ? 1 : (rawSentiment == 0 ? -1 : 0);
        double confidence = item.path("confidence").asDouble(0d);
        JsonNode tagNode = post("/rpc/2.0/nlp/v2/comment_tag", content, true);
        if (tagNode.path("error_code").asInt() != 282130 && !tagNode.path("items").isArray()) {
            throw new Technical("百度观点接口返回结构不符");
        }
        List<Opinion> opinions = new ArrayList<>();
        for (JsonNode it : tagNode.path("items")) {
            String prop = it.path("prop").asText("");
            if (!prop.isBlank()) {
                opinions.add(new Opinion(prop, it.path("adj").asText(""), it.path("sentiment").asText("")));
            }
        }
        return new BaiduJudgement(mapped, label(mapped), confidence, opinions,
                sentiment.toString() + "|" + tagNode.toString());
    }

    private JsonNode post(String path, String text, boolean opinion) {
        NlpProperties.Baidu cfg = properties.getBaidu();
        // 保留真实 cause（超时是 SocketTimeoutException，5xx 是带错误码的 Technical），
        // 否则故障类别会被抹平成「调用失败」，无法区分超时和语义问题。
        Throwable last = null;
        for (int attempt = 0; attempt <= Math.max(cfg.getMaxRetries(), 0); attempt++) {
            try {
                ObjectNode body = mapper.createObjectNode().put("text", text);
                if (opinion) {
                    // 数码评论使用百度 3C 行业类型，避免采用默认餐饮类型。
                    body.put("type", 13);
                }
                JsonNode response = mapper.readTree(http("POST",
                        cfg.getBaseUrl() + path + "?charset=UTF-8&access_token=" + token(), body.toString()));
                if (response == null || !response.isObject()) {
                    throw new Technical("百度返回非 JSON 对象");
                }
                JsonNode error = response.get("error_code");
                if (error != null) {
                    int code = error.asInt(-1);
                    if (opinion && code == 282130) {
                        return response;
                    }
                    if (code == 110 || code == 111) {
                        invalidateToken();
                    }
                    throw new Technical("百度 NLP 错误码 " + code);
                }
                return response;
            } catch (NotConfigured e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                last = e;
                log.warn("百度 NLP 调用失败 attempt={} path={} err={}", attempt, path, e.toString());
            }
        }
        throw new Technical("百度 NLP 调用失败: " + describe(last), last);
    }

    private static String describe(Throwable last) {
        if (last == null) {
            return "unknown";
        }
        if (last instanceof Technical) {
            return last.getMessage() == null ? Technical.UNKNOWN : last.getMessage();
        }
        return last.getClass().getSimpleName() + (last.getMessage() == null ? "" : " " + last.getMessage());
    }

    private synchronized void invalidateToken() {
        token = null;
        tokenExpireAt = 0;
    }

    private synchronized String token() throws IOException {
        long now = System.currentTimeMillis();
        if (token != null && now < tokenExpireAt) {
            return token;
        }
        NlpProperties.Baidu cfg = properties.getBaidu();
        String url = cfg.getBaseUrl() + "/oauth/2.0/token?grant_type=client_credentials&client_id="
                + URLEncoder.encode(cfg.getApiKey(), StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(cfg.getSecretKey(), StandardCharsets.UTF_8);
        JsonNode node = mapper.readTree(http("POST", url, ""));
        String value = node.path("access_token").asText("");
        if (value.isBlank()) {
            throw new Technical("百度取 token 失败: " + "凭证或服务不可用");
        }
        token = value;
        tokenExpireAt = now + Math.max(node.path("expires_in").asLong(2_592_000L) - 600L, 600L) * 1000L;
        return token;
    }

    private String http(String method, String url, String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(properties.getBaidu().getTimeoutMs());
        conn.setReadTimeout(properties.getBaidu().getTimeoutMs());
        conn.setRequestProperty("Content-Type", "application/json;charset=utf-8");
        try {
            if (!body.isEmpty()) {
                conn.setDoOutput(true);
                try (var output = conn.getOutputStream()) {
                    output.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Technical("百度接口 HTTP " + code);
            }
            try (var input = conn.getInputStream()) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String label(int sentiment) {
        return sentiment > 0 ? "好评" : (sentiment < 0 ? "差评" : "中评");
    }
}
