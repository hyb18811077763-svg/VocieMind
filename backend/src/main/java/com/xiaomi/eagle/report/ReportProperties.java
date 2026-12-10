package com.xiaomi.eagle.report;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 日报 V2 配置。
 *
 * <p>开关默认开启（新入口可用），定时提交默认关闭：演示环境没有上游 Spark/NLP 批次，
 * 每天 07:00 自动生成只会制造 WAITING_DATA 噪声。生产按 {@code scheduler-enabled=true} 打开。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "eagle.report")
public class ReportProperties {

    /** 总开关：关闭后提交/补跑都拒绝。 */
    private boolean enabled = true;

    /** 自动周报业务开关（定时触发已移交 XXL-JOB voicemindWeeklyReportJob，日报仅支持用户按需发起）。 */
    private boolean weeklySchedulerEnabled = true;

    /** XXL-JOB 执行器启用标识：开启后本地 ReportWorker 停止重复扫描 WAITING_DATA 状态的自动周报，交由 voicemindWeeklyReadinessJob 巡检。 */
    private boolean xxlJobEnabled = false;

    /** 自动周报登记参考 Cron（默认上海时区每周一 07:30，由 XXL-JOB Admin 统一调度）。 */
    private String weeklyCron = "0 30 7 ? * MON";

    /** 自动周报目标数据集范围（留空则沿用系统默认数据集）。 */
    private String weeklyDatasetKey = "";

    /** 自动周报数据最迟交付容忍小时数（超过可走人工补跑/降级判定）。 */
    private int weeklyLateCutoffHours = 24;

    /** DataSnapshot 报告版本最短保留天数与安全余量天数。 */
    private long snapshotRetentionDays = 30L;
    private long snapshotSafetyMarginDays = 7L;

    /** 是否跳过报告库内冗余本地快照文档写入（确认 Analytics 快照全量可用后可灰度关闭）。 */
    private boolean skipRedundantLocalSnapshotDoc = false;

    /** 业务日期时区，统一 Asia/Shanghai。 */
    private String zone = "Asia/Shanghai";

    /** 工作线程扫描间隔（处理 PENDING 任务与超时租约恢复）。 */
    private long tickMs = 15_000L;

    /** 数据未就绪时的重查间隔。 */
    private int checkIntervalSeconds = 20;

    /** 等待上游数据的最长时间，超过即失败并告警。 */
    private int maxWaitSeconds = 900;

    /** 同一业务任务最多执行轮次。 */
    private int maxAttempts = 3;

    /** 等待数据的复查上限：到点仍不就绪则 FAILED，绝不带着不完整数据发布。 */
    private int maxWaitChecks = 12;

    /** 失败后的重试间隔。 */
    private int retryDelaySeconds = 45;

    /** 领取租约；过期任务可被其它实例重新领取。 */
    private int leaseSeconds = 180;

    /** 模型调用超时。 */
    private long analysisTimeoutMs = 30_000L;

    /** 模型/校验失败后的有限重试次数（复用同一快照）。 */
    private int analysisAttempts = 3;

    /** 趋势点数（日报取业务日往前 N 天）。 */
    private int trendDays = 7;

    /** 快照里保留的 SKU 明细条数。 */
    private int maxSkus = 20;

    /** 快照里保留的证据评论条数。 */
    private int maxEvidence = 20;

    /** 标签分布最多保留条数。 */
    private int maxTagBuckets = 10;

    /** 结论校验的最小样本量。 */
    private int minSample = 20;

    /** 指标口径版本：口径变了就换版本，旧快照不再复用。 */
    private String metricVersion = "report-metrics-v1";

    /**
     * 指标来源：{@code l6}（默认，与看板/问答共用 MetricContract 口径）或 {@code legacy}
     * （旧的 MySQL 统计，只在 L6 不可用时显式启用）。
     *
     * <p>为什么默认必须是 l6：日报、看板、问答引用同一句「差评率」时不能各算一套。
     * 真机就是这样出的两份数：L6 说 T=1、C=1、N=1，日报却因为 MySQL 没数据写成 0。
     *
     * <p>legacy 一旦启用，报告会带 {@code METRIC_SOURCE_DEGRADED} 标记并降级成基础版，
     * 免得有人把两套口径的数字当成同一件事。
     */
    private String metricSource = "l6";

    /**
     * L6 查询失败时是否自动回落 legacy（默认 false）。
     *
     * <p>默认关闭：口径不一致的兜底比没有报告更危险。只有明确接受「这份报告走旧口径」
     * 的场景（例如生产迁移期）才打开，且回落结果一律标记降级。
     */
    private boolean legacyFallbackEnabled = false;

    /** 日报专用模型：留空则沿用 AI 运行配置（Nacos/本地），不在这里硬编码。 */
    private String analysisModel = "";

    /** 日报解释温度；负数表示沿用运行配置。 */
    private double analysisTemperature = -1d;

    /** 日报输出上限；0 表示沿用运行配置。 */
    private int analysisMaxTokens = 0;

    /** 日报提示词版本，写进执行记录，便于追溯「这份解读是哪版提示词写的」。 */
    private String promptVersion = "report-analysis-v1";

    /** 提示词覆盖（本地应急用）；留空用内置模板。 */
    private String promptSystem = "";

    /** 趋势方向判定的持平区间（百分点）。 */
    private double deltaFlat = 0.2d;

    /** 比率比对容差（百分点）。 */
    private double rateTolerance = 0.6d;

    /** 通知开关（本地为日志投递）。 */
    private boolean notifyEnabled = true;

    /** 通知失败重试次数。 */
    private int notifyAttempts = 3;

    /** 通知通道：log（默认）/ webhook。 */
    private String notifyChannel = "log";

    /** webhook 地址（企业微信/邮件网关）。 */
    private String notifyWebhookUrl = "";

    /** webhook 超时。 */
    private long notifyTimeoutMs = 3000L;

    /** 就绪模式：demo（本地数据集/导入批次）/ prod（Spark+NLP+ES 上游探测）。 */
    private String readinessMode = "demo";

    /**
     * 允许提交的 scopeKey 白名单（数据集维度）。
     *
     * <p>留空时只允许「当前数据集」的三个域（user/demo/official）与默认数据集，
     * 保证「不传 scopeKey 就沿用现有配置」的旧行为；显式配置则额外放行官方/其它租户数据集。
     * 不允许前端任意拼 key：报告的范围键决定数字归属。
     */
    private List<String> allowedScopeKeys = new ArrayList<>();

    /** 官方数据集（ds:*:official）的就绪判定是否走 official_ingest_batch / OfficialReadinessService。 */
    private boolean officialReadinessEnabled = true;

    /** 生产就绪探测地址：Spark 批次、NLP 复核、ES 查询。 */
    private String upstreamSparkUrl = "";
    private String upstreamNlpUrl = "";
    private String upstreamEsUrl = "";
    private long upstreamTimeoutMs = 2000L;

    /** 报告正文存储：rdb（默认，首版）/ mongo（生产）。 */
    private String bodyStore = "rdb";

    /** MongoDB 连接串；未配置时发布阶段才会失败，不影响启动。 */
    private String mongodbUri = "";

    /** MongoDB 库名。 */
    private String mongodbDatabase = "eagle";

    /** MongoDB 集合名。 */
    private String mongodbCollection = "report_bodies";
}
