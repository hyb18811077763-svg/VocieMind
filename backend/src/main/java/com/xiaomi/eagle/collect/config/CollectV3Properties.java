package com.xiaomi.eagle.collect.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采集层 V3 运行参数。
 *
 * <p>V3 入口默认关闭：现有 MOCK 采集与美妆演示链路不受影响，只有显式打开
 * {@code eagle.collect.v3.enabled=true} 才会装配 RocketMQ / Hive / 员工消费者。
 * 关闭时已归档数据、任务和待发送记录一律保留，不回滚、不清理。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "eagle.collect.v3")
public class CollectV3Properties {

    /** V3 总开关。 */
    private boolean enabled = false;

    /** 定时触发开关；关闭时只接受手动提交。 */
    private boolean schedulerEnabled = false;

    /** 定时器扫描间隔。 */
    private long schedulerIntervalMs = 60_000;

    /** 单个任务的条数上限，超过直接拒绝建批次。 */
    private int maxItemsLimit = 200;

    /** 单批次任务数上限。 */
    private int maxTasksPerBatch = 20;

    /** 允许访问的目标主机白名单；受控目标解析的第一步。 */
    private List<String> allowedHosts = new ArrayList<>(List.of("127.0.0.1", "localhost"));

    /**
     * 允许访问的目标端口。只白名单主机还不够：127.0.0.1 上的 22 / 3306 / 6379 同样能被打到，
     * 来源模板一旦写错就是拿采集器当内网探测工具。
     *
     * <p>默认放开 80/443（正常站点）、8080（内置样本源）、18082（中文评论测试站）。
     * 生产按实际端口收紧，不用改代码。
     */
    private List<Integer> allowedPorts = new ArrayList<>(List.of(80, 443, 8080, 18082));

    /** 内置可控 HTTP 样本源；只在验证环境打开。 */
    private boolean demoSourceEnabled = false;

    /** 受控数据源定义：source 名 → 允许的目标前缀与目标模板。 */
    private Map<String, SourceDefinition> sources = new LinkedHashMap<>();

    /** 定时计划未显式配置来源时使用的来源名。 */
    private String defaultSourceName = "demo";

    /**
     * 平台 → 受控数据源名，按「平台=数据源名」逐条配置。
     *
     * <p>用字符串列表而不是 Map：中文平台名做 map key 在 Spring 的
     * {@code ConfigurationPropertyName} 里不合法，写成 {@code 京东: jd} 会在启动时绑定失败。
     * 列表元素的值不做名称解析，中文没问题。
     *
     * <p>定时计划只认显式映射：映射表里没有、也没有同名 source 的平台直接报配置错误，
     * 不再拿 {@link #defaultSourceName} 顶上——demo 源不能冒充正式数据源。
     */
    private List<String> platformSources = new ArrayList<>();

    /** 解析后的「平台 → 数据源」映射；格式不对直接报配置错误，不静默跳过。 */
    public Map<String, String> platformSourceMap() {
        Map<String, String> map = new LinkedHashMap<>();
        for (String rule : platformSources) {
            if (rule == null || rule.isBlank()) {
                continue;
            }
            int idx = rule.indexOf('=');
            if (idx <= 0 || idx == rule.length() - 1) {
                throw new IllegalStateException(
                        "eagle.collect.v3.platform-sources 配置格式错误：「" + rule + "」应为「平台=数据源名」");
            }
            map.put(rule.substring(0, idx).trim(), rule.substring(idx + 1).trim());
        }
        return map;
    }


    /**
     * 平台未映射时是否允许退回 {@link #defaultSourceName}。
     *
     * <p>默认 false。打开等于允许「未映射平台抓 demo 源」，只能用于本地演示，
     * 否则线上会安静地采到假数据而没人发现。
     */
    private boolean allowDefaultSourceFallback = false;

    private final Http http = new Http();

    private final Outbox outbox = new Outbox();

    private final Employee employee = new Employee();

    private final Rocketmq rocketmq = new Rocketmq();

    private final Hive hive = new Hive();

    /** 归档台账参数。 */
    private final Archive archive = new Archive();

    /** 老板侧对账：补齐缺的后继事件与批次汇总。 */
    private boolean reconcileEnabled = true;
    private long reconcileIntervalMs = 30_000;

    /**
     * 任务恢复开关：员工崩溃/被杀后，按执行租约过期把任务重新派发。
     *
     * <p>没有它，「员工领取后退出」只能等截止时间判失败——任务不可继续，
     * 而文档要求「服务中断后任务可继续」。
     */
    private boolean recoveryEnabled = true;

    /** 每轮恢复最多处理多少条：防止一次积压把扫描线程和 MQ 打满。 */
    private int recoveryMaxPerRound = 20;

    /**
     * 任务总截止时间（秒，从任务创建算起）。
     *
     * <p>超过它仍未终结的任务由老板侧对账收敛为失败：员工结果永远送不回来时，
     * 批次不会永久停在 RUNNING。
     */
    private int taskDeadlineSeconds = 300;

    /**
     * 约定采集起点：水位的初始值是它的前一天。
     *
     * <p>取「起点」而不是「今天」是为了让回填有明确的边界：起点之前的日期不要求覆盖，
     * 起点当天没采过就是缺口。
     */
    private String watermarkBaseDate = "";

    /** 约定起点：配置为空/非法时取当天，绝不因为一个可选配置让规划器启动失败。 */
    public java.time.LocalDate watermarkBase() {
        if (watermarkBaseDate == null || watermarkBaseDate.isBlank()) {
            return java.time.LocalDate.now();
        }
        try {
            return java.time.LocalDate.parse(watermarkBaseDate.trim());
        } catch (Exception e) {
            return java.time.LocalDate.now();
        }
    }

    /** 按来源模板拼目标地址；没有模板时明确报错，不做猜测。 */
    public String buildTarget(String sourceName, String sku) {
        SourceDefinition def = sources.get(sourceName);
        if (def == null || def.getTargetTemplate() == null || def.getTargetTemplate().isBlank()) {
            throw new IllegalStateException("来源 " + sourceName + " 未配置 target-template，无法生成目标地址");
        }
        return def.getTargetTemplate().replace("{sku}", sku == null ? "" : sku);
    }

    /**
     * 带业务日的目标：模板里可含 {@code {date}}（ISO yyyy-MM-dd）。
     *
     * <p>按日采集的数据源必须把日期编进目标地址，否则「同一天重抓」拿到的其实是当天最新数据，
     * 覆盖记录就没有意义。模板没有 {date} 时原样返回，兼容只按商品抓全量的源。
     */
    public String buildTarget(String sourceName, String sku, java.time.LocalDate bizDate) {
        String url = buildTarget(sourceName, sku);
        return bizDate == null ? url : url.replace("{date}", bizDate.toString());
    }

    /**
     * 解析平台应使用的受控数据源名。
     *
     * <p>顺序固定：{@link #platformSources} 显式映射 → 与平台同名的 source → 显式开启的
     * {@link #defaultSourceName} 兜底。都没有时返回 {@code null}，由调用方报配置错误，
     * 绝不静默回退到 demo 源。
     */
    public String sourceForPlatform(String platform) {
        if (platform == null || platform.isBlank()) {
            return null;
        }
        String key = platform.trim();
        String mapped = platformSourceMap().get(key);
        if (mapped != null && !mapped.isBlank()) {
            String name = mapped.trim();
            return sources.containsKey(name) ? name : null;
        }
        if (sources.containsKey(key)) {
            return key;
        }
        if (allowDefaultSourceFallback && defaultSourceName != null
                && sources.containsKey(defaultSourceName)) {
            return defaultSourceName;
        }
        return null;
    }

    /** 平台没有可用数据源映射时的原因；可用时返回 {@code null}。 */
    public String sourceIssueForPlatform(String platform) {
        if (platform == null || platform.isBlank()) {
            return "计划未选择平台，无法解析采集数据源";
        }
        if (sourceForPlatform(platform) != null) {
            return null;
        }
        String mapped = platformSourceMap().get(platform.trim());
        if (mapped != null && !mapped.isBlank()) {
            return "平台「" + platform + "」映射的数据源「" + mapped
                    + "」未在 eagle.collect.v3.sources 中登记，拒绝提交批次";
        }
        return "平台「" + platform + "」未配置正式数据源映射（eagle.collect.v3.platform-sources 或同名 source），"
                + "拒绝回退到 " + defaultSourceName + " 源";
    }

    /** 一个受控数据源：名字 + 类型 + 允许的目标前缀。 */
    @Getter
    @Setter
    public static class SourceDefinition {
        /** 来源标识，写进归档的 source 列（HTTP / MOCK …）。 */
        private String source = "HTTP";
        /** 允许的目标前缀；目标 URL 必须以它开头，否则视为越界。 */
        private String baseUrl;
        /** 目标模板，{@code {sku}} 会被替换；用于把定时计划翻译成具体目标。 */
        private String targetTemplate;
    }

    /** 员工侧访问参数。 */
    @Getter
    @Setter
    public static class Http {
        private int connectTimeoutMs = 3000;
        private int readTimeoutMs = 5000;
        /** 单次任务最多翻页数。 */
        private int maxPages = 3;
    }

    /** 老板侧派发重试参数。 */
    @Getter
    @Setter
    public static class Outbox {
        private int maxAttempts = 5;
        private long retryDelaySeconds = 5;
        private long dispatchIntervalMs = 3000;
        private int batchSize = 20;
    }

    /** 员工侧执行参数。 */
    @Getter
    @Setter
    public static class Employee {
        private int consumerThreads = 2;
        private long leaseSeconds = 120;
        private int resultMaxAttempts = 5;
        private long resultRetryDelaySeconds = 5;
        private long resultDispatchIntervalMs = 3000;
    }

    /** RocketMQ 接入参数。 */
    @Getter
    @Setter
    public static class Rocketmq {
        private String nameServer = "127.0.0.1:9876";
        private String producerGroup = "voicemind-collect-v3-producer";
        /** 消费者是否随应用启动；单测里置 false，只测业务逻辑。 */
        private boolean consumersEnabled = true;
        /** 消费失败后的最大重投次数。 */
        private int maxReconsumeTimes = 5;
    }

    /** 归档台账参数。 */
    @Getter
    @Setter
    public static class Archive {
        /** 领取租约（秒）：写入期间别人不抢，到期允许接管。 */
        private int claimSeconds = 120;
        /** 单个归档单元的最大尝试次数，耗尽收敛为失败。 */
        private int maxAttempts = 5;
    }

    /** Hive 归档参数。 */
    @Getter
    @Setter
    public static class Hive {
        private boolean enabled = true;
        private String url = "jdbc:hive2://127.0.0.1:10000/default";
        private String user = "hive";
        private String password = "";
        /** 归档库名；首次写入时自动建库建表。 */
        private String database = "voicemind_collect";
        /** 写完是否回查校验（COUNT）；关掉只用于本地冒烟，不作为交付证据。 */
        private boolean verify = true;
        private int statementTimeoutSeconds = 180;
        private int connectTimeoutMs = 5000;
        /**
         * 单次 Hive 调用的等待上限（秒）。
         *
         * <p>hive-jdbc 的 Thrift socket 不认 query timeout，这个上限由 HiveCallGuard
         * 在应用侧兜住：超时就中断并关闭连接，消费线程继续处理别的任务。
         */
        private int callTimeoutSeconds = 60;
    }
}
