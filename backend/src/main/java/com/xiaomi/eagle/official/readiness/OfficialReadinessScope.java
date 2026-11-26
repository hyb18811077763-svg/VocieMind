package com.xiaomi.eagle.official.readiness;

import com.xiaomi.eagle.official.OfficialTimes;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 就绪判定的<b>范围</b>：数据集 + 商品 + 平台 + 日期窗口（+ 治理版本）。
 *
 * <p>为什么必须带范围：只按 {@code datasetKey} 判「就绪」会把两件事混成一件——
 * 「整个数据集已经投影了 3 条」和「我要发的这一天、这个 SKU 有数据」。真机就是这样：
 * SKU 7002、2026-11-25 被判 READY（理由「整个数据集已投影 3 条」），
 * 而当天唯一一条命中在 11-24，报告上线后当天数字恒为 0——
 * <b>全数据集可见 ≠ 本范围就绪</b>，读者看到的是一个「看起来真零」的缺数据。
 *
 * <p>所以窗口 {@code [from, to]} 是<b>含首尾的自然日</b>（日报一天，周报七天），
 * 换成查询用的左闭右开区间只在 {@link #fromEpochMs()} / {@link #toEpochMsExclusive()} 里算一次。
 *
 * @param datasetKey         数据集键（如 {@code ds:美妆:official}）
 * @param sku                商品 SKU；空表示全盘
 * @param platform           平台过滤（空表示不限平台）
 * @param from               窗口首日（含）
 * @param to                 窗口末日（含）
 * @param timezone           业务时区（默认 Asia/Shanghai）
 * @param governanceRevision 治理版本（指标政策/映射版本）：进 revision，避免借别的治理版本复验
 */
public record OfficialReadinessScope(String datasetKey, String sku, String platform,
                                     LocalDate from, LocalDate to, String timezone,
                                     String governanceRevision) {

    public OfficialReadinessScope {
        datasetKey = datasetKey == null ? null : datasetKey.trim();
        sku = StringUtils.hasText(sku) ? sku.trim() : null;
        platform = StringUtils.hasText(platform) ? platform.trim() : null;
        timezone = StringUtils.hasText(timezone) ? timezone.trim() : OfficialTimes.ZONE.getId();
        governanceRevision = StringUtils.hasText(governanceRevision) ? governanceRevision.trim() : null;
        if (from != null && to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("就绪范围结束日早于开始日：" + from + "~" + to);
        }
    }

    /** 全盘范围（不带 SKU 维度）。 */
    public static OfficialReadinessScope wholeDataset(String datasetKey, LocalDate from, LocalDate to) {
        return new OfficialReadinessScope(datasetKey, null, null, from, to, null, null);
    }

    /** 报告侧构造：SKU 可为空。 */
    public static OfficialReadinessScope of(String datasetKey, String sku, LocalDate from, LocalDate to) {
        return new OfficialReadinessScope(datasetKey, sku, null, from, to, null, null);
    }

    public OfficialReadinessScope withPlatform(String platform) {
        return new OfficialReadinessScope(datasetKey, sku, platform, from, to, timezone, governanceRevision);
    }

    public OfficialReadinessScope withGovernanceRevision(String revision) {
        return new OfficialReadinessScope(datasetKey, sku, platform, from, to, timezone, revision);
    }

    public boolean hasSku() {
        return sku != null;
    }

    public boolean hasPlatform() {
        return platform != null;
    }

    public boolean wholeDataset() {
        return sku == null;
    }

    /** 窗口只到某一天（日报）：用于「真零」判定的边界说明。 */
    public boolean singleDay() {
        return from != null && from.equals(to);
    }

    /** 窗口起点（含），按业务时区换算成毫秒；无窗口时返回 null。 */
    public Long fromEpochMs() {
        return from == null ? null : from.atStartOfDay(OfficialTimes.ZONE).toInstant().toEpochMilli();
    }

    /** 窗口终点（不含），按业务时区换算成毫秒；无窗口时返回 null。 */
    public Long toEpochMsExclusive() {
        return to == null ? null : to.plusDays(1).atStartOfDay(OfficialTimes.ZONE).toInstant().toEpochMilli();
    }

    /**
     * 范围身份串：进 revision，也用于「发布前复验必须是同一个范围」的比对。
     *
     * <p>没有这一段，两个不同范围（SKU 7002 / SKU 7001）可能算出同样的 revision，
     * 复验就会拿别的范围的凭据放过本范围。
     */
    public String key() {
        return "ds=" + datasetKey
                + "|sku=" + (sku == null ? "*" : sku)
                + "|platform=" + (platform == null ? "*" : platform)
                + "|window=" + (from == null ? "-" : from) + ".." + (to == null ? "-" : to)
                + "|tz=" + timezone
                + "|gov=" + (governanceRevision == null ? "-" : governanceRevision);
    }

    /** 给运维/前端看的一句话（点名数据集、SKU、平台、窗口）。 */
    public String describe() {
        return "数据集 " + datasetKey
                + "，范围 " + (sku == null ? "全盘" : "SKU " + sku)
                + "，平台 " + (platform == null ? "不限" : platform)
                + "，窗口 " + (from == null ? "未指定" : from + "~" + to)
                + "（" + timezone + "）";
    }

    /** 序列化视图：进快照/日志，键名与报告 payload 的 scope 块一致。 */
    public Map<String, Object> view() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasetKey", datasetKey);
        out.put("sku", sku);
        out.put("platform", platform);
        out.put("from", from == null ? null : from.toString());
        out.put("to", to == null ? null : to.toString());
        out.put("timezone", timezone);
        out.put("wholeDataset", wholeDataset());
        out.put("governanceRevision", governanceRevision);
        return out;
    }
}
