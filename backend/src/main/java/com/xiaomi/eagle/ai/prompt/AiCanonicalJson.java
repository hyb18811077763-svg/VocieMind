package com.xiaomi.eagle.ai.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;

/**
 * 规范化 JSON 与 SHA-256：给配置内容算「内容哈希」。
 *
 * <p>为什么不直接 hash 原始 YAML 字节：注释、缩进、键顺序变化不应让所有缓存失效；
 * 但只要正文空格变了就是内容变更。所以先把对象转成「键按字典序、无空格、LF 换行」的
 * 规范 JSON，再对 UTF-8 字节做 SHA-256。
 */
public final class AiCanonicalJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiCanonicalJson() {
    }

    /** 返回规范 JSON 字符串；null 视为 null 字面量。 */
    public static String canonical(Object value) {
        JsonNode node = MAPPER.valueToTree(value);
        return write(canonicalize(node));
    }

    /** SHA-256 十六进制小写。 */
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    /** 26 位前缀 + "nc1-"：总长 28，兼容常见 32 长度列，又不与旧 fix-v2 撞值。 */
    public static String effectiveVersion(String promptHash, String runtimeHash) {
        String raw = sha256(promptHash + "|" + runtimeHash);
        return "nc1-" + raw.substring(0, 24);
    }

    private static JsonNode canonicalize(JsonNode node) {
        if (node == null || node.isNull()) {
            return MAPPER.nullNode();
        }
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            Iterator<String> it = node.fieldNames();
            while (it.hasNext()) {
                names.add(it.next());
            }
            Collections.sort(names);
            ObjectNode sorted = MAPPER.createObjectNode();
            for (String name : names) {
                sorted.set(name, canonicalize(node.get(name)));
            }
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode array = MAPPER.createArrayNode();
            for (JsonNode child : node) {
                array.add(canonicalize(child));
            }
            return array;
        }
        return node;
    }

    private static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException("规范 JSON 序列化失败", e);
        }
    }
}
