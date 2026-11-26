package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.Utf8Text;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 报告范围键的解析与白名单校验。
 *
 * <p>为什么不能「请求传什么就用什么」：scopeKey 决定任务落库的业务键、就绪检查查哪个数据集、
 * 以及报告里所有数字属于谁。让前端任意拼一个 {@code ds:别家:official} 进来，
 * 就等于把跨租户读数做成了功能。
 *
 * <p>真机事故：提交 {@code scopeKey=ds:美妆:official} 被丢掉，任务落成
 * {@code ds:-:user}（行业名丢了 → 拼出 {@code -}），就绪永远卡在 IMPORT_BATCH。
 * 所以这里只做三件事：解析、校验、原样保留；缺省时才回到「当前数据集」。
 *
 * <p>允许的形态只有两种：
 * <ul>
 *   <li>{@code ds:<名称>:<user|demo|official>} —— 数据集键本身；</li>
 *   <li>{@code ds:<名称>:<user|demo|official>|sku:<sku>} —— 追加单品维度。</li>
 * </ul>
 */
public final class ReportScopes {

    public static final String PREFIX = "ds:";

    /** 数据集后缀只允许这三种：用户域、演示、官方。不允许自由发挥。 */
    public static final List<String> TAILS = List.of("user", "demo", "official");

    /** 名称部分：中文/字母/数字/下划线/短横，长度受限。 */
    private static final Pattern NAME = Pattern.compile("[\\p{IsHan}A-Za-z0-9_\\-]{1,32}");

    /** sku 维度：与商品维表一致的安全字符集。 */
    private static final Pattern SKU = Pattern.compile("[A-Za-z0-9_.\\-]{1,64}");

    private ReportScopes() {
    }

    /**
     * 解析并校验范围。
     *
     * @param requestedScope 外部传入的 scopeKey / datasetKey；空表示「沿用当前配置」
     * @param industry       当前数据集行业（默认值来源）
     * @param simulated      当前数据集是否演示
     * @param extras         额外允许的数据集键（配置项）
     */
    public static ReportModels.ReportScope resolve(String reportType, LocalDate bizDate, String requestedScope,
                                                   String sku, String industry, boolean simulated,
                                                   Collection<String> extras) {
        if (requestedScope == null || requestedScope.isBlank()) {
            return ReportModels.ReportScope.of(reportType, bizDate, industry, simulated, sku);
        }
        String raw = requestedScope.trim();
        String datasetPart = raw;
        String skuPart = null;
        int bar = raw.indexOf('|');
        if (bar >= 0) {
            datasetPart = raw.substring(0, bar).trim();
            skuPart = raw.substring(bar + 1).trim();
            if (!skuPart.toLowerCase(Locale.ROOT).startsWith("sku:")) {
                throw new BusinessException(400, "scopeKey 只支持 |sku: 维度：" + raw);
            }
            skuPart = skuPart.substring(4).trim();
            if (!SKU.matcher(skuPart).matches()) {
                throw new BusinessException(400, "scopeKey 里的 sku 不合法：" + skuPart);
            }
        }
        if (!validDatasetKey(datasetPart)) {
            throw new BusinessException(400, "scopeKey 格式不合法（应为 ds:<名称>:<user|demo|official>）："
                    + raw);
        }
        Set<String> allowed = whitelist(industry, simulated, extras);
        if (!allowed.contains(datasetPart)) {
            throw new BusinessException(400, "scopeKey 不在允许范围内：" + datasetPart
                    + "；允许：" + String.join(",", allowed));
        }
        String effectiveSku = sku == null || sku.isBlank() ? skuPart : sku.trim();
        return ReportModels.ReportScope.ofDataset(reportType, bizDate, datasetPart, effectiveSku);
    }

    /** 白名单：配置项 + 当前数据集的 user/demo/official 三个域 + 默认数据集。 */
    public static Set<String> whitelist(String industry, boolean simulated, Collection<String> extras) {
        Set<String> allowed = new LinkedHashSet<>();
        if (extras != null) {
            extras.stream()
                    .filter(item -> item != null && !item.isBlank())
                    .map(String::trim)
                    .filter(ReportScopes::validDatasetKey)
                    .forEach(allowed::add);
        }
        for (String name : namesOf(industry)) {
            for (String tail : TAILS) {
                allowed.add(PREFIX + name + ":" + tail);
            }
        }
        allowed.add(PREFIX + "default:user");
        allowed.add(PREFIX + "default:demo");
        return allowed;
    }

    /** 单个数据集键（不含 sku 维度）是否白名单内，供就绪/发布侧复用。 */
    public static boolean allows(String datasetKey, String industry, boolean simulated,
                                 Collection<String> extras) {
        return datasetKey != null && whitelist(industry, simulated, extras).contains(datasetKey.trim());
    }

    public static boolean official(String datasetKey) {
        return datasetKey != null && datasetKey.trim().endsWith(":official");
    }

    /**
     * 从业务范围键里取数据集键：{@code ds:美妆:demo|sku:星耀} → {@code ds:美妆:demo}。
     *
     * <p>对象级授权按「数据集 + SKU 集合」判定，所以比对数据集时必须去掉 {@code |sku:} 段，
     * 否则同一个数据集下的单品报告会被判成越权。
     */
    public static String datasetKeyOf(String scopeKey) {
        if (scopeKey == null || scopeKey.isBlank()) {
            return "";
        }
        String raw = scopeKey.trim();
        int bar = raw.indexOf('|');
        return (bar >= 0 ? raw.substring(0, bar) : raw).trim();
    }

    /**
     * 从业务范围键里取 SKU 段：{@code ds:美妆:demo|sku:7002} → {@code 7002}；全盘报告返回空串。
     *
     * <p>授权按 SKU 集合收口时，必须能区分「全盘」与「某一单品」：全盘把未授权的单品一起聚合了，
     * 所以只有拿到整个数据集（或 {@code sku:*}）的调用者才允许读。
     */
    public static String skuOf(String scopeKey) {
        if (scopeKey == null || scopeKey.isBlank()) {
            return "";
        }
        String raw = scopeKey.trim();
        int bar = raw.indexOf('|');
        if (bar < 0) {
            return "";
        }
        String tail = raw.substring(bar + 1).trim();
        if (!tail.toLowerCase(Locale.ROOT).startsWith("sku:")) {
            return "";
        }
        return tail.substring(4).trim();
    }

    /** 单个数据集键（不含 sku 段）是否合法，供授权配置解析复用。 */
    public static boolean isDatasetKey(String key) {
        return validDatasetKey(key);
    }

    /** 报告窗口（含首尾）：日报一天，周报七天；与 DataReadinessService 的算法保持一致。 */
    public static LocalDate[] window(String reportType, LocalDate bizDate) {
        LocalDate end = bizDate == null ? LocalDate.now(ReportJobService.ZONE).minusDays(1) : bizDate;
        LocalDate start = ReportModels.WEEKLY.equalsIgnoreCase(reportType) ? end.minusDays(6) : end;
        return new LocalDate[]{start, end};
    }

    private static List<String> namesOf(String industry) {
        List<String> names = new ArrayList<>();
        // 行业名可能来自历史库（乱码）：先修再用，否则白名单只会有 ds:---:official
        String clean = Utf8Text.repairOr(industry, "").trim();
        if (clean.isEmpty()) {
            return names;
        }
        if (validName(clean)) {
            names.add(clean);
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (!lower.equals(clean) && validName(lower)) {
            names.add(lower);
        }
        return names;
    }

    private static boolean validDatasetKey(String key) {
        if (key == null || !key.startsWith(PREFIX)) {
            return false;
        }
        String[] parts = key.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 2) {
            return false;
        }
        return validName(parts[0]) && TAILS.contains(parts[1]);
    }

    private static boolean validName(String name) {
        return NAME.matcher(name).matches();
    }
}
