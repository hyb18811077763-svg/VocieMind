package com.xiaomi.eagle.ai.agentscope;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本轮工具证据：按调用顺序保留每一条独立结果，不用 Map 合并覆盖。
 *
 * <p>两个商品都返回 today.badRate 时，如果按 key 合并，后一个会覆盖前一个，
 * 模型引用「60%」就分不清是谁的。这里每条证据有独立 evidenceId，指标路径精确到条目。
 */
public class EvidenceBundle {

    /** 单条证据：工具名、入参、范围、原始 data。 */
    public record EvidenceItem(String evidenceId, String tool, Map<String, Object> arguments,
                               Map<String, Object> scope, Map<String, Object> data) {
    }

    private final List<EvidenceItem> items = new ArrayList<>();
    private final Set<String> mentionedSkus = new LinkedHashSet<>();

    public synchronized EvidenceItem add(String tool, Map<String, Object> arguments,
                                         Map<String, Object> scope, Map<String, Object> data) {
        String id = "e" + (items.size() + 1);
        EvidenceItem item = new EvidenceItem(id, tool,
                arguments == null ? Map.of() : new LinkedHashMap<>(arguments),
                scope == null ? Map.of() : new LinkedHashMap<>(scope),
                data == null ? Map.of() : new LinkedHashMap<>(data));
        items.add(item);
        Object sku = data == null ? null : data.get("sku");
        if (sku instanceof String s && !s.isBlank()) {
            mentionedSkus.add(s);
        }
        return item;
    }

    public synchronized List<EvidenceItem> items() {
        return List.copyOf(items);
    }

    public synchronized boolean isEmpty() {
        return items.isEmpty();
    }

    public synchronized Set<String> mentionedSkus() {
        return Set.copyOf(mentionedSkus);
    }

    /** 按 evidenceId 找条目；不存在返回 null，由校验器拒绝而不是猜。 */
    public synchronized EvidenceItem byId(String evidenceId) {
        for (EvidenceItem item : items) {
            if (item.evidenceId().equals(evidenceId)) {
                return item;
            }
        }
        return null;
    }

    /**
     * 解析 JSON Pointer 风格路径（如 /today/badRate），返回原始值；找不到返回 null。
     * 不抛异常：模型写错路径时应被校验器判无效，而不是让整次请求 500。
     */
    public static Object resolve(Map<String, Object> data, String path) {
        if (data == null || path == null || path.isBlank()) {
            return null;
        }
        Object current = data;
        for (String raw : path.split("/")) {
            if (raw.isEmpty()) {
                continue;
            }
            String token = raw.replace("~1", "/").replace("~0", "~");
            if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(token)) {
                    return null;
                }
                current = map.get(token);
            } else if (current instanceof List<?> list) {
                try {
                    int idx = Integer.parseInt(token);
                    if (idx < 0 || idx >= list.size()) {
                        return null;
                    }
                    current = list.get(idx);
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return current;
    }

    /** 供 Java 侧组装 metrics：只取最后一条带 today 的工具结果，不伪造合并。 */
    public synchronized Map<String, Object> lastMetrics() {
        for (int i = items.size() - 1; i >= 0; i--) {
            Object today = items.get(i).data().get("today");
            if (today instanceof Map<?, ?> map) {
                Map<String, Object> out = new LinkedHashMap<>();
                map.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        }
        return Map.of();
    }

    /** 本轮全部证据的扁平列表，给 Java 做数字白名单和引用展示。 */
    public synchronized List<Map<String, Object>> asList() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (EvidenceItem item : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("evidenceId", item.evidenceId());
            m.put("tool", item.tool());
            m.put("arguments", item.arguments());
            m.put("scope", item.scope());
            m.put("data", item.data());
            list.add(m);
        }
        return list;
    }
}
