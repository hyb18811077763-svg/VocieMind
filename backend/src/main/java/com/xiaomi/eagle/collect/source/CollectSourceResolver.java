package com.xiaomi.eagle.collect.source;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;

/**
 * 来源解析的唯一入口：数据库来源与配置文件来源在这里汇成一份「平台 → 来源」。
 *
 * <p>为什么不能各读各的：手动采集读 properties、定时计划读 properties、页面读数据库，
 * 就会出现「页面显示来源 A、定时任务实际抓 B」。解析顺序固定且只有这一处：
 * <ol>
 *   <li>数据库里该平台启用的来源（平台唯一键保证最多一个）；</li>
 *   <li>配置的 {@code platform-sources} 显式映射；</li>
 *   <li>与平台同名的配置来源；</li>
 *   <li>显式开启 {@code allow-default-source-fallback} 时才退回默认来源。</li>
 * </ol>
 * 都没有就返回 {@code null}，由调用方报出具体原因——绝不静默挑一个源，那等于拿演示数据冒充正式数据。
 */
@Component
@RequiredArgsConstructor
public class CollectSourceResolver {

    private final CollectSourceRepository repository;
    private final CollectV3Properties properties;
    private final CollectTargetGuard guard;

    /** 解析结果：来源标识、类型、允许前缀、目标模板、配置版本、是否只读（来自配置文件）。 */
    public record ResolvedSource(String code, String type, String baseUrl, String targetTemplate,
                                 int version, boolean builtin) {

        /** 是否按日取数：模板里有 {date} 就必须在定时执行时把业务日填进去。 */
        public boolean needsDate() {
            return targetTemplate != null && targetTemplate.contains("{date}");
        }
    }

    /** 平台对应的来源；没有可用来源时返回 null。 */
    public ResolvedSource resolveForPlatform(String platform) {
        if (platform == null || platform.isBlank()) {
            return null;
        }
        String key = platform.trim();
        CollectSource db = repository.findByPlatformIgnoreCase(key).orElse(null);
        if (db != null) {
            if (!Boolean.TRUE.equals(db.getEnabled())) {
                return null;
            }
            return new ResolvedSource(db.getCode(), db.getSourceType(), db.getBaseUrl(),
                    db.getTargetTemplate(), db.getConfigVersion() == null ? 0 : db.getConfigVersion(), false);
        }
        String mapped = mappingFor(key);
        ResolvedSource config = mapped != null && !mapped.isBlank() ? fromConfig(mapped.trim()) : null;
        if (config != null) {
            return config;
        }
        ResolvedSource sameName = fromConfig(key);
        if (sameName != null) {
            return sameName;
        }
        if (properties.isAllowDefaultSourceFallback()) {
            return fromConfig(properties.getDefaultSourceName());
        }
        return null;
    }

    /** 按稳定来源标识取来源（提交批次里显式指定 source 时用）。 */
    public ResolvedSource byCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        CollectSource db = repository.findByCode(code.trim()).orElse(null);
        if (db != null) {
            if (!Boolean.TRUE.equals(db.getEnabled())) {
                return null;
            }
            return new ResolvedSource(db.getCode(), db.getSourceType(), db.getBaseUrl(),
                    db.getTargetTemplate(), db.getConfigVersion() == null ? 0 : db.getConfigVersion(), false);
        }
        return fromConfig(code.trim());
    }

    /** 平台解析不出来源时的原因（给页面与提交回执用）；可用时返回 null。 */
    public String issueForPlatform(String platform) {
        if (platform == null || platform.isBlank()) {
            return "未选择平台，无法解析采集来源";
        }
        if (resolveForPlatform(platform) != null) {
            return null;
        }
        CollectSource db = repository.findByPlatformIgnoreCase(platform.trim()).orElse(null);
        if (db != null && !Boolean.TRUE.equals(db.getEnabled())) {
            return "平台「" + platform + "」绑定的来源「" + db.getCode() + "」已停用，请先在采集来源里启用或改绑";
        }
        String mapped = mappingFor(platform.trim());
        if (mapped != null && !mapped.isBlank()) {
            return "平台「" + platform + "」映射的来源「" + mapped + "」未登记（数据库或配置里都没有）";
        }
        return "平台「" + platform + "」没有绑定采集来源：请在「采集来源」里新增并绑定该平台";
    }

    /** 按模板拼目标地址；日期为空时保留 {date} 视为配置错误，交给调用方暴露。 */
    public String buildTarget(ResolvedSource source, String sku, LocalDate bizDate) {
        if (source == null) {
            throw new IllegalStateException("未解析到采集来源，无法生成目标地址");
        }
        String template = source.targetTemplate();
        if (template == null || template.isBlank()) {
            throw new IllegalStateException("来源 " + source.code() + " 未配置目标模板");
        }
        String url = template.replace("{sku}", sku == null ? "" : sku);
        if (source.needsDate()) {
            if (bizDate == null) {
                throw new IllegalStateException("来源 " + source.code() + " 的模板包含 {date}，缺少业务日");
            }
            url = url.replace("{date}", bizDate.toString());
        }
        if (url.contains("{sku}") || url.contains("{date}")) {
            throw new IllegalStateException("来源 " + source.code() + " 的目标模板仍有未替换的占位符: " + url);
        }
        URI uri = guard.validate(url);
        return uri.toString();
    }

    /** 平台映射也大小写不敏感：页面显示的平台名来自维护人员输入，不该因为大小写就解析失败。 */
    private String mappingFor(String platform) {
        Map<String, String> map = properties.platformSourceMap();
        String direct = map.get(platform);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(platform)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 配置文件里的来源：source 字段当类型，name 当标识。
     *
     * <p>大小写不敏感匹配：平台在数据库里统一存大写（TEST / DEMO-DAILY），
     * 配置里的来源名是小写（demo-daily）。只做精确匹配会让「明明有这个配置来源」被报成
     * 「没有绑定采集来源」，运维照着提示去新增，反而多出一个重复来源。
     */
    private ResolvedSource fromConfig(String name) {
        Map<String, CollectV3Properties.SourceDefinition> sources = properties.getSources();
        if (sources == null || sources.isEmpty()) {
            return null;
        }
        String key = sources.containsKey(name) ? name : null;
        if (key == null) {
            for (String candidate : sources.keySet()) {
                if (candidate != null && candidate.equalsIgnoreCase(name)) {
                    key = candidate;
                    break;
                }
            }
        }
        if (key == null) {
            return null;
        }
        CollectV3Properties.SourceDefinition def = sources.get(key);
        name = key;
        if (def == null || def.getBaseUrl() == null || def.getBaseUrl().isBlank()) {
            return null;
        }
        return new ResolvedSource(name, def.getSource() == null ? "HTTP" : def.getSource().toUpperCase(Locale.ROOT),
                def.getBaseUrl(), def.getTargetTemplate(), 0, true);
    }
}
