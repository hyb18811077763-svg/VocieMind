package com.xiaomi.eagle.ai.prompt;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 远端/本地 AI 配置的严格解析与校验（纯函数，无 Spring 依赖，便于单测）。
 *
 * <p>原则：宁可整份拒绝，也不静默截断或猜测。所有上限是 Java 常量，不随远端变化。
 * 解析只产出不可变 record；不读取、不记录任何正文到日志。
 */
public final class AiConfigParser {

    public static final int MAX_YAML_BYTES = 64 * 1024;
    public static final int MAX_TEXT_CHARS = 8000;
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** 允许的模型白名单：换供应商/模型另行审批，不让配置指向任意服务。 */
    private static final Set<String> ALLOWED_MODELS = Set.of("deepseek-chat");
    private static final Set<String> ALLOWED_PROVIDERS = Set.of("agentscope", "rule");

    private static final Set<String> PROMPT_ROOT_KEYS = Set.of("schemaVersion", "version", "prompts");
    private static final Set<String> PROMPT_KINDS = Set.of("agent", "analysis");
    private static final Set<String> PROMPT_FIELDS = Set.of("role", "guidance", "examples");
    private static final Set<String> RUNTIME_ROOT_KEYS = Set.of("schemaVersion", "version", "runtime");
    private static final Set<String> RUNTIME_FIELDS = Set.of("provider", "agentEnabled", "model",
            "temperature", "maxOutputTokens", "modelBudgetMs", "requestTimeoutMs",
            "maxToolCalls", "maxModelCalls", "historyTurns", "historyChars");
    /** 这些键出现在远端文档里说明有人试图把凭证塞进配置中心，整份拒绝。 */
    private static final List<String> CREDENTIAL_KEYS = List.of("apikey", "api_key", "password",
            "passwd", "secret", "token", "accesskey", "access_key", "credential");

    private AiConfigParser() {
    }

    // ------------------------------------------------------------------ 提示词

    public static AiPromptBundle parsePrompts(String yaml) {
        Map<String, Object> root = loadMap(yaml, "提示词");
        requireOnlyKeys(root, PROMPT_ROOT_KEYS, "prompts 根节点");
        int schema = requireInt(root, "schemaVersion", 1, 1);
        if (schema != AiPromptBundle.SCHEMA_VERSION) {
            throw new AiConfigException("OUT_OF_RANGE", "schemaVersion 只支持 1");
        }
        String version = requireVersion(root);

        Object promptsNode = root.get("prompts");
        if (!(promptsNode instanceof Map<?, ?> prompts) || prompts.isEmpty()) {
            throw new AiConfigException("MISSING_FIELD", "缺少 prompts 段");
        }
        for (Object key : prompts.keySet()) {
            String name = String.valueOf(key);
            if (!PROMPT_KINDS.contains(name)) {
                throw new AiConfigException("UNKNOWN_FIELD", "prompts 下不支持 " + name);
            }
        }
        Map<String, Object> agent = section(prompts, "agent");
        Map<String, Object> analysis = section(prompts, "analysis");
        return new AiPromptBundle(schema, version,
                requireText(agent, "role", false),
                requireText(agent, "guidance", false),
                optionalText(agent, "examples"),
                requireText(analysis, "role", false),
                requireText(analysis, "guidance", false),
                optionalText(analysis, "examples"));
    }

    // ------------------------------------------------------------------ 运行参数

    /**
     * @param fallback 本地启动参数；远端缺少某字段时不允许回退，只用于「没有远端文档」的场景
     */
    public static AiRuntimeSettings parseRuntime(String yaml) {
        Map<String, Object> root = loadMap(yaml, "运行参数");
        requireOnlyKeys(root, RUNTIME_ROOT_KEYS, "runtime 根节点");
        int schema = requireInt(root, "schemaVersion", 1, 1);
        if (schema != 1) {
            throw new AiConfigException("OUT_OF_RANGE", "schemaVersion 只支持 1");
        }
        String version = requireVersion(root);
        Object runtimeNode = root.get("runtime");
        if (!(runtimeNode instanceof Map<?, ?>) || ((Map<?, ?>) runtimeNode).isEmpty()) {
            throw new AiConfigException("MISSING_FIELD", "缺少 runtime 段");
        }
        Map<String, Object> runtime = asMap(runtimeNode);
        for (Object key : runtime.keySet()) {
            String name = String.valueOf(key);
            if (!RUNTIME_FIELDS.contains(name)) {
                throw new AiConfigException("UNKNOWN_FIELD", "runtime 下不支持 " + name);
            }
        }
        String provider = requireString(runtime, "provider").toLowerCase(Locale.ROOT);
        if (!ALLOWED_PROVIDERS.contains(provider)) {
            throw new AiConfigException("OUT_OF_RANGE", "provider 只能是 agentscope 或 rule");
        }
        boolean agentEnabled = requireBoolean(runtime, "agentEnabled");
        String model = requireString(runtime, "model");
        if (!ALLOWED_MODELS.contains(model)) {
            throw new AiConfigException("OUT_OF_RANGE", "model 首期只允许 deepseek-chat");
        }
        double temperature = requireDouble(runtime, "temperature", 0.0d, 1.0d);
        int maxOutputTokens = requireInt(runtime, "maxOutputTokens", 128, 4096);
        long modelBudget = requireLong(runtime, "modelBudgetMs", 2000L, 60000L);
        long requestTimeout = requireLong(runtime, "requestTimeoutMs",
                modelBudget + 1000L, 70000L);
        int maxToolCalls = requireInt(runtime, "maxToolCalls", 1, 12);
        int maxModelCalls = requireInt(runtime, "maxModelCalls", 1, 16);
        int historyTurns = requireInt(runtime, "historyTurns", 1, 10);
        int historyChars = requireInt(runtime, "historyChars", 2000, 20000);
        return new AiRuntimeSettings(version, provider, agentEnabled, model, temperature,
                maxOutputTokens, modelBudget, requestTimeout, maxToolCalls, maxModelCalls,
                historyTurns, historyChars);
    }

    /** 用本地 AiProperties 构造默认 runtime（等同于「没有远端运行参数」）。 */
    public static AiRuntimeSettings localRuntime(String provider, boolean agentEnabled, String model,
                                                 double temperature, int maxOutputTokens,
                                                 long modelBudgetMs, long requestTimeoutMs,
                                                 int maxToolCalls, int maxModelCalls,
                                                 int historyTurns, int historyChars) {
        return new AiRuntimeSettings(AiRuntimeSettings.LOCAL_VERSION,
                normalizeProvider(provider), agentEnabled,
                ALLOWED_MODELS.contains(model) ? model : "deepseek-chat",
                clamp(temperature, 0.0d, 1.0d),
                (int) clamp(maxOutputTokens, 128, 4096),
                (long) clamp(modelBudgetMs, 2000, 60000),
                (long) clamp(requestTimeoutMs, modelBudgetMs + 1000L, 70000),
                (int) clamp(maxToolCalls, 1, 12),
                (int) clamp(maxModelCalls, 1, 16),
                (int) clamp(historyTurns, 1, 10),
                (int) clamp(historyChars, 2000, 20000));
    }

    public static String promptHash(AiPromptBundle bundle) {
        return AiCanonicalJson.sha256(AiCanonicalJson.canonical(bundle));
    }

    public static String runtimeHash(AiRuntimeSettings settings) {
        return AiCanonicalJson.sha256(AiCanonicalJson.canonical(settings));
    }

    // ------------------------------------------------------------------ YAML 基础

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadMap(String yaml, String what) {
        if (yaml == null || yaml.isBlank()) {
            throw new AiConfigException("EMPTY_CONFIG", what + "内容为空");
        }
        if (yaml.getBytes(StandardCharsets.UTF_8).length > MAX_YAML_BYTES) {
            throw new AiConfigException("TOO_LARGE", what + "超过 64KiB");
        }
        Object root;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(5);
            options.setNestingDepthLimit(20);
            options.setCodePointLimit(MAX_YAML_BYTES);
            root = new Yaml(new SafeConstructor(options)).load(yaml);
        } catch (AiConfigException e) {
            throw e;
        } catch (Exception e) {
            // 不把 SnakeYAML 原文（可能含配置片段）带进异常消息
            throw new AiConfigException("YAML_INVALID", what + "不是合法 YAML");
        }
        if (!(root instanceof Map<?, ?> map) || map.isEmpty()) {
            throw new AiConfigException("EMPTY_CONFIG", what + "顶层必须是映射");
        }
        rejectCredentialKeys(map);
        return (Map<String, Object>) map;
    }

    private static void rejectCredentialKeys(Object node) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT)
                        .replace("-", "").replace("_", "");
                if (CREDENTIAL_KEYS.contains(key)) {
                    throw new AiConfigException("CREDENTIAL_FIELD", "配置中不允许出现凭证字段");
                }
                rejectCredentialKeys(entry.getValue());
            }
        } else if (node instanceof Iterable<?> list) {
            for (Object item : list) {
                rejectCredentialKeys(item);
            }
        }
    }

    private static void requireOnlyKeys(Map<String, Object> map, Set<String> allowed, String where) {
        for (String key : map.keySet()) {
            if (!allowed.contains(key)) {
                throw new AiConfigException("UNKNOWN_FIELD", where + " 出现未知字段 " + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object node) {
        return (Map<String, Object>) node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<?, ?> parent, String name) {
        Object node = parent.get(name);
        if (!(node instanceof Map<?, ?> map) || map.isEmpty()) {
            throw new AiConfigException("MISSING_FIELD", "缺少 prompts." + name);
        }
        Map<String, Object> typed = (Map<String, Object>) map;
        requireOnlyKeys(typed, PROMPT_FIELDS, "prompts." + name);
        return typed;
    }

    private static String requireVersion(Map<String, Object> root) {
        String version = requireString(root, "version");
        if (!VERSION.matcher(version).matches()) {
            throw new AiConfigException("OUT_OF_RANGE", "version 只允许 1～64 位字母数字与 ._-");
        }
        return version;
    }

    private static String requireText(Map<String, Object> map, String field, boolean allowEmpty) {
        Object raw = map.get(field);
        if (raw == null) {
            throw new AiConfigException("MISSING_FIELD", "缺少 " + field);
        }
        if (!(raw instanceof String text)) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 必须是字符串");
        }
        if (text.length() > MAX_TEXT_CHARS) {
            throw new AiConfigException("OUT_OF_RANGE", field + " 超过 8000 字符");
        }
        if (!allowEmpty && text.isBlank()) {
            throw new AiConfigException("MISSING_FIELD", field + " 不能为空");
        }
        return text;
    }

    private static String optionalText(Map<String, Object> map, String field) {
        Object raw = map.get(field);
        if (raw == null) {
            return "";
        }
        return requireText(map, field, true);
    }

    private static String requireString(Map<String, Object> map, String field) {
        Object raw = map.get(field);
        if (!(raw instanceof String text) || text.isBlank()) {
            if (raw == null) {
                throw new AiConfigException("MISSING_FIELD", "缺少 " + field);
            }
            throw new AiConfigException("TYPE_MISMATCH", field + " 必须是非空字符串");
        }
        return text.trim();
    }

    private static int requireInt(Map<String, Object> map, String field, int min, int max) {
        long value = requireLong(map, field, min, max);
        return (int) value;
    }

    private static long requireLong(Map<String, Object> map, String field, long min, long max) {
        Object raw = map.get(field);
        if (raw == null) {
            throw new AiConfigException("MISSING_FIELD", "缺少 " + field);
        }
        if (raw instanceof Boolean || raw instanceof String) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 必须是数字");
        }
        if (!(raw instanceof Number number)) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 必须是数字");
        }
        double asDouble = number.doubleValue();
        if (Double.isNaN(asDouble) || Double.isInfinite(asDouble)) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 不能是 NaN/Infinity");
        }
        long value = number.longValue();
        if (value < min || value > max) {
            throw new AiConfigException("OUT_OF_RANGE", field + " 超出允许范围");
        }
        return value;
    }

    private static double requireDouble(Map<String, Object> map, String field, double min, double max) {
        Object raw = map.get(field);
        if (raw == null) {
            throw new AiConfigException("MISSING_FIELD", "缺少 " + field);
        }
        if (raw instanceof Boolean || raw instanceof String || !(raw instanceof Number number)) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 必须是数字");
        }
        double value = number.doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 不能是 NaN/Infinity");
        }
        if (value < min || value > max) {
            throw new AiConfigException("OUT_OF_RANGE", field + " 超出允许范围");
        }
        return value;
    }

    private static boolean requireBoolean(Map<String, Object> map, String field) {
        Object raw = map.get(field);
        if (raw == null) {
            throw new AiConfigException("MISSING_FIELD", "缺少 " + field);
        }
        if (!(raw instanceof Boolean value)) {
            throw new AiConfigException("TYPE_MISMATCH", field + " 必须是布尔值");
        }
        return value;
    }

    private static String normalizeProvider(String provider) {
        String p = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_PROVIDERS.contains(p) ? p : "rule";
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 去重后的声明版本集合：用于状态展示与测试断言。 */
    public static Set<String> declaredVersions(AiConfigSnapshot snapshot) {
        Set<String> set = new LinkedHashSet<>();
        set.add(snapshot.promptDeclaredVersion());
        set.add(snapshot.runtimeDeclaredVersion());
        return set;
    }
}
