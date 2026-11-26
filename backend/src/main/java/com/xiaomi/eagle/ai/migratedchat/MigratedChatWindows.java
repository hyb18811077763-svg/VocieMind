package com.xiaomi.eagle.ai.migratedchat;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 时间窗解析：一次问答只在这里算一次绝对日期，后续计划、工具、校验共用。
 *
 * <p>规则（验收文档 ①）：
 * <ul>
 *   <li>锚点是「业务日期」：用户明确指定的绝对日期 &gt; 有效的页面/演示业务日期 &gt; Asia/Shanghai 的请求日期；</li>
 *   <li>「最近 N 个完整自然日」= 业务锚点之前的 N 天，例如锚点 2026-11-20、N=7 得到 11-13~11-19；</li>
 *   <li>取数按左闭右开：{@link Window#start()} 含、{@link Window#endExclusive()} 不含；
 *       对 MVP 的闭区间查询用 {@link Window#endInclusive()}；</li>
 *   <li>数据覆盖不足时返回限制说明，不硬造数据；两期比较各自判断覆盖。</li>
 * </ul>
 *
 * <p>为什么单独成类：时间窗是最容易被模型和页面筛选改来改去的地方，
 * 把「怎么算」从计划构建器里拆出来，才能对着边界日直接写断言。
 */
public final class MigratedChatWindows {

    /** 业务日期的默认时区：远东区「今天」与服务器时区不一致时，以这里为准。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private MigratedChatWindows() {
    }

    /**
     * @param start          起始日（含）
     * @param endExclusive   结束日（不含）= 锚点日
     * @param compareStart   对比期起始日（含），不需要比较时为 null
     * @param compareEndExclusive 对比期结束日（不含）
     */
    public record Window(LocalDate start, LocalDate endExclusive, LocalDate compareStart,
                         LocalDate compareEndExclusive, List<String> limitations) {

        public LocalDate endInclusive() {
            return endExclusive.minusDays(1);
        }

        public LocalDate compareEndInclusive() {
            return compareEndExclusive == null ? null : compareEndExclusive.minusDays(1);
        }

        public boolean hasComparison() {
            return compareStart != null && compareEndExclusive != null;
        }

        public long days() {
            return java.time.temporal.ChronoUnit.DAYS.between(start, endExclusive);
        }
    }

    /** 请求日期（上海时区）。 */
    public static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    /**
     * @param anchor    业务锚点：本期窗口在它前一天结束
     * @param days      回看的完整自然日数
     * @param min       数据可用起始日
     * @param max       数据可用结束日
     * @param compare   是否需要对比期（同样长度的前一段）
     */
    public static Window resolve(LocalDate anchor, int days, LocalDate min, LocalDate max, boolean compare) {
        List<String> limitations = new ArrayList<>();
        int span = Math.max(1, days);
        LocalDate dataMin = min == null ? anchor.minusDays(365) : min;
        LocalDate dataMax = max == null ? anchor.minusDays(1) : max;

        LocalDate endExclusive = anchor == null ? today() : anchor;
        if (endExclusive.isAfter(dataMax.plusDays(1))) {
            endExclusive = dataMax.plusDays(1);
            limitations.add("业务日期晚于数据截止日 " + dataMax + "，本期窗口按数据截止日对齐");
        }
        LocalDate start = endExclusive.minusDays(span);
        if (start.isBefore(dataMin)) {
            start = dataMin;
            long covered = java.time.temporal.ChronoUnit.DAYS.between(dataMin, endExclusive);
            limitations.add("数据只覆盖 " + covered + " 个完整自然日，少于请求的 " + span + " 天");
        }

        LocalDate compareStart = null;
        LocalDate compareEnd = null;
        if (compare) {
            compareEnd = start;
            compareStart = compareEnd.minusDays(span);
            if (compareStart.isBefore(dataMin)) {
                compareStart = dataMin;
                limitations.add("对比期早于数据起始日 " + dataMin + "，对比窗口不完整");
            }
        }
        return new Window(start, endExclusive, compareStart, compareEnd, limitations);
    }
}
