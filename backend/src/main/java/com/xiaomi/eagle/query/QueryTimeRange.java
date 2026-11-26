package com.xiaomi.eagle.query;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 查询时间范围：Asia/Shanghai 下的左闭右开区间 {@code [fromInclusive, toExclusive)}。
 *
 * <p>为什么必须是左闭右开：相邻两天如果都闭区间，边界那一毫秒会被算两次；
 * 上报到 ES 时一律 {@code gte from} + {@code lt to}，与关系库、日报口径一致。
 *
 * <p>为什么存 LocalDateTime 而不是 Instant：口径按上海自然日划分，
 * 存本地时间再换算 epoch millis 可以避免「UTC 跨日」把昨天的评论算进今天。
 */
public record QueryTimeRange(LocalDateTime fromInclusive, LocalDateTime toExclusive) {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public QueryTimeRange {
        if (fromInclusive == null || toExclusive == null) {
            throw new IllegalArgumentException("查询时间范围不能为空");
        }
        if (!toExclusive.isAfter(fromInclusive)) {
            throw new IllegalArgumentException("查询结束时间必须晚于开始时间（左闭右开）");
        }
    }

    /** 最近 N 个完整自然日，不含今天：today=2026-11-25、days=7 → [11-18 00:00, 11-25 00:00)。 */
    public static QueryTimeRange lastFullDays(int days, LocalDate today) {
        if (days <= 0) {
            throw new IllegalArgumentException("默认窗口天数必须为正数");
        }
        return new QueryTimeRange(today.minusDays(days).atStartOfDay(), today.atStartOfDay());
    }

    /** 相邻等长时段的上一周期（用于环比 / 单问题趋势）。 */
    public QueryTimeRange previousPeriod() {
        long days = days();
        return new QueryTimeRange(fromInclusive.minusDays(days), toExclusive.minusDays(days));
    }

    public long startEpochMillis() {
        return fromInclusive.atZone(ZONE).toInstant().toEpochMilli();
    }

    public long endEpochMillis() {
        return toExclusive.atZone(ZONE).toInstant().toEpochMilli();
    }

    public long days() {
        return ChronoUnit.DAYS.between(fromInclusive.toLocalDate(), toExclusive.toLocalDate());
    }

    /** 覆盖的发布月份（跨月查询要拆多个月度索引）。 */
    public List<YearMonth> months() {
        List<YearMonth> months = new ArrayList<>();
        YearMonth end = YearMonth.from(toExclusive.minusNanos(1));
        for (YearMonth m = YearMonth.from(fromInclusive); !m.isAfter(end); m = m.plusMonths(1)) {
            months.add(m);
        }
        return months;
    }

    /** 与 ES date_histogram 的 day 桶对齐的自然日列表。 */
    public List<LocalDate> daysList() {
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate d = fromInclusive.toLocalDate(); d.isBefore(toExclusive.toLocalDate()); d = d.plusDays(1)) {
            dates.add(d);
        }
        return dates;
    }

    public Instant startInstant() {
        return fromInclusive.atZone(ZONE).toInstant();
    }

    public Instant endInstant() {
        return toExclusive.atZone(ZONE).toInstant();
    }
}
