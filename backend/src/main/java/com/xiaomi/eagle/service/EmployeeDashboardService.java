package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 员工看板服务 —— 「先看趋势，再定位问题」。
 *
 * <p>首页两块核心内容：
 * <ol>
 *   <li><b>整体负面趋势</b>：柱形为每日负面评论数，折线为每日负面占比（左轴条数 / 右轴百分比）。
 *       数量看规模，占比判断是不是只因为总评论量增长，二者配合才能定位恶化。</li>
 *   <li><b>机型问题增长榜</b>：机型 + 具体问题的本期 / 上期条数、增量与增幅，
 *       按增加条数降序（增幅作辅助），避免小基数高增幅误导。</li>
 * </ol>
 *
 * <p><b>口径</b>：
 * <pre>
 * 负面占比 = 负面评论数 ÷ 同范围内有效情感分类评论总数 × 100%（正面＋中性＋负面）
 * 上期     = 当前范围之前紧邻、同天数且不重叠的周期，使用相同筛选与口径
 * 数量增量 = 本期 − 上期；增幅 = (本期 − 上期) ÷ 上期 × 100%
 * </pre>
 * 上期为 0 且本期 &gt; 0 显示「新增」；两期均 0 显示「—」；占比变化用「个百分点」。
 */
@Service
@RequiredArgsConstructor
public class EmployeeDashboardService {

    private final EntityManager entityManager;
    private final CommentQueryBuilder queryBuilder;
    private final MonitoringService monitoring;

    /** 快速增长问题的判定规则（未确认项，集中在此可配置）。 */
    @Value("${eagle.growth.min-delta:10}")
    private int minDelta;

    @Value("${eagle.growth.min-growth:50}")
    private double minGrowth;

    @Value("${eagle.growth.min-sample:20}")
    private int minSample;

    // ------------------------------------------------------------ DTO

    /** 趋势点。 */
    public record NegTrendPoint(String period, long total, long bad, Double badRate) {
    }

    /** 负面趋势结果。 */
    public record NegTrend(int days, String startDate, String endDate,
                           long total, long bad, Double badRate,
                           long prevTotal, long prevBad, Double prevBadRate,
                           Double badRateChange, Double totalGrowth, Double badGrowth,
                           List<NegTrendPoint> points) {
    }

    /** 增长榜一行。 */
    public record GrowthRow(String sku, String problem, long cur, long prev, long delta,
                            String growthText, List<Long> spark) {
    }

    /** 增长榜结果。 */
    public record Growth(int days, List<GrowthRow> rows, int fastGrowing, Map<String, Object> rule) {
    }

    // ------------------------------------------------------------ 负面趋势

    /** 近 N 天的每日负面评论数与负面占比，并与上一个同长度周期对比。 */
    @Transactional(readOnly = true)
    public NegTrend negativeTrend(MetricQuery query, int days) {
        Window w = resolveWindow(query, days);

        MetricQuery base = withoutDates(query);
        Map<String, Object> params = queryBuilder.newParams();
        String where = queryBuilder.where(base, params);

        StringBuilder jpql = new StringBuilder(
                "select c.publishTime, c.sentiment from Comment c where " + where
                        + " and c.publishTime >= :from and c.publishTime < :to");
        Map<String, Object> all = new HashMap<>(params);
        all.put("from", w.prevStart().atStartOfDay());
        all.put("to", w.curEnd().plusDays(1).atStartOfDay());
        Query q = entityManager.createQuery(jpql.toString());
        all.forEach(q::setParameter);

        // 按日聚合：[总数, 正面, 中性, 负面]
        Map<String, long[]> cur = new LinkedHashMap<>();
        Map<String, long[]> prev = new LinkedHashMap<>();
        for (Object obj : q.getResultList()) {
            Object[] row = (Object[]) obj;
            LocalDateTime time = (LocalDateTime) row[0];
            if(row[1]==null) continue;
            int sentiment = ((Number) row[1]).intValue();
            if(sentiment < -1 || sentiment > 1) continue;
            LocalDate d = time.toLocalDate();
            Map<String, long[]> target = !d.isBefore(w.curStart()) ? cur : prev;
            long[] b = target.computeIfAbsent(d.toString(), k -> new long[4]);
            b[0]++;
            if (sentiment > 0) {
                b[1]++;
            } else if (sentiment < 0) {
                b[3]++;
            } else {
                b[2]++;
            }
        }

        List<NegTrendPoint> points = new ArrayList<>();
        for (int i = 0; i < w.days(); i++) {
            String day = w.curStart().plusDays(i).toString();
            long[] b = cur.getOrDefault(day, new long[]{0, 0, 0, 0});
            Double rate = b[0] == 0 ? null : round(b[3] * 100.0 / b[0]);
            points.add(new NegTrendPoint(day, b[0], b[3], rate));
        }

        long[] curSum = sum(cur);
        long[] prevSum = sum(prev);
        Double curRate = curSum[0] == 0 ? null : round(curSum[3] * 100.0 / curSum[0]);
        Double prevRate = prevSum[0] == 0 ? null : round(prevSum[3] * 100.0 / prevSum[0]);
        // 占比变化用「个百分点」，数量变化用增幅
        Double rateChange = (curRate == null || prevRate == null) ? null : round(curRate - prevRate);
        Double totalGrowth = growth(curSum[0], prevSum[0]);
        Double badGrowth = growth(curSum[3], prevSum[3]);

        return new NegTrend(w.days(), w.curStart().toString(), w.curEnd().toString(),
                curSum[0], curSum[3], curRate,
                prevSum[0], prevSum[3], prevRate,
                rateChange, totalGrowth, badGrowth, points);
    }

    // ------------------------------------------------------------ 问题增长榜

    /** 机型 + 负面问题的本期 / 上期对比，按增加条数降序。 */
    @Transactional(readOnly = true)
    public Growth problemGrowth(MetricQuery query, int days) {
        var result=monitoring.workspace(query,days,null,null,null,null,"delta",false,null,null,1,1,1);
        @SuppressWarnings("unchecked")
        List<MonitoringService.Issue> all=(List<MonitoringService.Issue>)result.get("allIssues");
        List<GrowthRow> rows=all.stream().limit(5).map(r->new GrowthRow(r.sku(),r.problem(),r.cur(),r.prev(),r.delta(),r.growth(),List.of())).toList();
        int fast=(int)all.stream().filter(r->r.cur()>=minSample&&r.delta()>=minDelta&&(r.prev()==0||(r.cur()-r.prev())*100.0/r.prev()>=minGrowth)).count();
        return new Growth(((MonitoringRules.Window)result.get("window")).days(),rows,fast,Map.of("minSample",minSample,"minDelta",minDelta,"minGrowth",minGrowth,"description","MVP可配置示例阈值；不代表已确认缺陷"));
    }

    // ------------------------------------------------------------ 内部

    /** 统计窗口：本期起止 + 上期（紧邻、同天数、不重叠）。 */
    private record Window(LocalDate curStart, LocalDate curEnd, LocalDate prevStart, int days) {
    }

    /**
     * 解析窗口：优先用筛选条里的自定义日期，否则按「近 N 天」回退。
     *
     * <p>上期 = 当前范围之前紧邻、同天数且不重叠的周期，两期使用完全相同的筛选与口径。
     */
    private Window resolveWindow(MetricQuery query, int days) {
        var w=MonitoringRules.window(query==null?null:query.getStartDate(),query==null?null:query.getEndDate(),days);
        return new Window(w.start(),w.end(),w.previousStart(),w.days());
    }

    private long[] sum(Map<String, long[]> map) {
        long[] s = new long[4];
        for (long[] b : map.values()) {
            for (int i = 0; i < 4; i++) {
                s[i] += b[i];
            }
        }
        return s;
    }

    /** 增幅：上期为 0 且本期大于 0 返回 null（前端显示「新增」），两期均 0 也返回 null。 */
    private Double growth(long cur, long prev) {
        if (prev == 0) {
            return null;
        }
        return round((cur - prev) * 100.0 / prev);
    }

    private String growthText(long cur, long prev) {
        if (prev == 0) {
            return cur > 0 ? "新增" : "—";
        }
        double g = (cur - prev) * 100.0 / prev;
        return String.format("%+.0f%%", g);
    }

    /** 去掉日期条件，避免与本服务自己的窗口条件冲突。 */
    private MetricQuery withoutDates(MetricQuery query) {
        MetricQuery copy = new MetricQuery();
        if (query == null) {
            return copy;
        }
        copy.setCategoryId(query.getCategoryId());
        copy.setBrandId(query.getBrandId());
        copy.setProductId(query.getProductId());
        copy.setSku(query.getSku());
        copy.setChannelId(query.getChannelId());
        return copy;
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
