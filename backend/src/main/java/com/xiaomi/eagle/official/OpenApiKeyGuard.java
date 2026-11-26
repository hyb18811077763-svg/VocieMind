package com.xiaomi.eagle.official;

import com.xiaomi.eagle.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * open-api 的 API Key 闸门（与演示用的 {@code AdminGuard} 平级、互不复用）。
 *
 * <p>为什么单独一个：{@code AdminGuard} 校验的是前端/运维用的演示口令，上游系统不该拿到它。
 *
 * <p>三条硬要求：
 * <ul>
 *   <li><b>fail-closed</b>：{@code api-keys} 为空时拒绝所有请求，绝不"没配就默认放行"；</li>
 *   <li>常量时间比较：{@link MessageDigest#isEqual} 且遍历全部 key，不提前返回，防时序侧信道；</li>
 *   <li>日志只打 key 尾 4 位，不落原文。</li>
 * </ul>
 */
@Slf4j
@Service
public class OpenApiKeyGuard {

    private final OfficialNlpProperties properties;

    public OpenApiKeyGuard(OfficialNlpProperties properties) {
        this.properties = properties;
    }

    /** 通过返回调用方标识（脱敏后的 key 尾 4 位）；不通过抛 401/403。 */
    public String require(String apiKey) {
        if (!properties.isEnabled()) {
            throw new BusinessException(403,
                    "官方 NLP 通道未启用（eagle.nlp.official.enabled=false），拒绝接收");
        }
        List<String> allowed = configuredKeys();
        if (allowed.isEmpty()) {
            throw new BusinessException(403,
                    "open-api 未配置 api-keys，按 fail-closed 拒绝所有请求（eagle.nlp.official.api-keys）");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(401, "缺少 X-Api-Key");
        }
        byte[] given = apiKey.trim().getBytes(StandardCharsets.UTF_8);
        boolean matched = false;
        for (String candidate : allowed) {
            // 不用 || 短路：每个 key 都走一遍常量时间比较，避免"第几个 key 命中"的时序差异
            boolean same = MessageDigest.isEqual(given, candidate.getBytes(StandardCharsets.UTF_8));
            matched |= same;
        }
        if (!matched) {
            log.warn("open-api 鉴权失败 key=****{} at={}", tail(apiKey), OfficialTimes.now());
            throw new BusinessException(403, "X-Api-Key 不正确");
        }
        String caller = "key:****" + tail(apiKey);
        log.info("open-api 鉴权通过 caller={} at={}", caller, OfficialTimes.now());
        return caller;
    }

    /** 已配置 key 数量（运维自检用，不返回明文）。 */
    public int configuredKeyCount() {
        return configuredKeys().size();
    }

    private List<String> configuredKeys() {
        String raw = properties.getApiKeys();
        List<String> keys = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return keys;
        }
        for (String part : raw.split(",")) {
            String v = part.trim();
            if (!v.isEmpty()) {
                keys.add(v);
            }
        }
        return keys;
    }

    private static String tail(String key) {
        String v = key == null ? "" : key.trim();
        return v.length() <= 4 ? v : v.substring(v.length() - 4);
    }
}
