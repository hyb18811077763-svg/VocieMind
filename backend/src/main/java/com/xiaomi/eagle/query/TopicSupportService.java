package com.xiaomi.eagle.query;

import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.official.readiness.OfficialReadinessView;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 八项专题的数据支撑（只返回结构，不做前端）。
 *
 * <p>专题之间必须共享同一份上下文与同一次指标快照：核心指标、趋势、情感分布、
 * 质量 Top5、平台贡献、同级对比任何一项各自开查，都会出现「同一屏里两个 T」。
 *
 * <p>唯一例外是「单问题趋势」与「环比」：它们必须换条件（换标签 / 换区间），
 * 但区间由同一 scope 派生（{@link QueryTimeRange#previousPeriod()}），不另定口径。
 */
@Service
public class TopicSupportService {

    private final QueryService queryService;
    private final ProductService productService;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final ObjectProvider<OfficialReadinessService> readinessProvider;
    private final ObjectProvider<com.xiaomi.eagle.service.AlertService> alertProvider;

    public TopicSupportService(QueryService queryService, ProductService productService,
                               MetricService metricService, MetricPolicy metricPolicy,
                               ObjectProvider<OfficialReadinessService> readinessProvider,
                               ObjectProvider<com.xiaomi.eagle.service.AlertService> alertProvider) {
        this.queryService = queryService;
        this.productService = productService;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.readinessProvider = readinessProvider;
        this.alertProvider = alertProvider;
    }

    public QueryViews.TopicBundle topics(QueryRequest request) {
        return topics(request, LocalDate.now(QueryTimeRange.ZONE));
    }

    public QueryViews.TopicBundle topics(QueryRequest request, LocalDate today) {
        QueryService.Opened opened = queryService.openResolved(request, today);
        QueryContext context = opened.context();
        MetricService.MetricRequest coreRequest = new MetricService.MetricRequest(
                List.of("T", "C", "N", "K", "N/T", "N/C",
                        "POSITIVE", "NEUTRAL", "NEGATIVE", "UNCONFIRMED", "PSI"),
                request.tagIds(), "day", true, true);
        MetricModels.MetricComputation current = metricService.compute(context, coreRequest);
        MetricModels.MetricComputation previous = metricService.previous(context, coreRequest);

        // PSI 与首排四项共用同一次聚合、同一个 resultVersion（不再单独查一次 P/N）
        MetricModels.MetricValue psi = current.value(MetricContract.MetricId.PSI);
        QueryViews.CoreView core = new QueryViews.CoreView(current.snapshot().total(),
                current.snapshot().negative(), current.snapshot().confirmed(),
                MetricService.ratio(current.snapshot().negative(), current.snapshot().total()),
                MetricService.ratio(current.snapshot().confirmed(), current.snapshot().total()),
                psiValue(psi), psiStatus(psi), psiReason(psi), MetricContract.MetricId.PSI.formula(),
                psi == null ? null : psi.numerator(), psi == null ? null : psi.denominator(),
                current.snapshot().resultVersion());

        QueryViews.TrendView trend = new QueryViews.TrendView(
                current.points().stream().map(QueryReadService::pointView).toList(), "day",
                watermark(current.snapshot()));

        // 情感分布与问答同一份：直接取用户看的四项计数，不再用 C-N 算「正面」、T-C 算「中评」
        Long confirmedPositive = countOf(current, MetricContract.MetricId.POSITIVE);
        Long neutral = countOf(current, MetricContract.MetricId.NEUTRAL);
        Long confirmedNegative = countOf(current, MetricContract.MetricId.NEGATIVE);
        Long unconfirmed = countOf(current, MetricContract.MetricId.UNCONFIRMED);
        long tagPositive = current.tags().stream()
                .mapToLong(tag -> Math.max(tag.total() - tag.negative(), 0)).sum();
        long tagNegative = current.tags().stream().mapToLong(MetricModels.TagBucket::negative).sum();
        QueryViews.SentimentView sentiment = new QueryViews.SentimentView(confirmedPositive, neutral,
                confirmedNegative, unconfirmed,
                ratioOrNull(unconfirmed, current.snapshot().total()), tagPositive, tagNegative,
                "标签口径按标签命中计（一条多标签会重复计入），与 sentiment 字段口径不同",
                sentimentStatus(confirmedPositive, neutral, confirmedNegative, unconfirmed,
                        current.snapshot().total()));

        // 两期候选标签取并集再排序：只拿本期 TopN 与上期比，会让「上期有、本期掉下去」的问题凭空消失
        java.util.Map<Long, MetricModels.TagBucket> previousTags = new java.util.LinkedHashMap<>();
        previous.tags().forEach(tag -> previousTags.put(tag.tagId(), tag));
        java.util.LinkedHashMap<Long, MetricModels.TagBucket> issueCandidates = new java.util.LinkedHashMap<>();
        current.tags().stream().filter(tag -> tag.negative() > 0)
                .sorted((a, b) -> Long.compare(b.negative(), a.negative())).limit(8)
                .forEach(tag -> issueCandidates.put(tag.tagId(), tag));
        previous.tags().stream().filter(tag -> tag.negative() > 0)
                .sorted((a, b) -> Long.compare(b.negative(), a.negative())).limit(8)
                .forEach(tag -> issueCandidates.putIfAbsent(tag.tagId(), tag));
        List<MetricModels.TagBucket> topIssues = issueCandidates.values().stream()
                .sorted((a, b) -> Long.compare(b.negative(), a.negative()))
                .limit(5)
                .toList();
        List<QueryViews.IssueView> issueViews = new ArrayList<>();
        int index = 0;
        for (MetricModels.TagBucket tag : topIssues) {
            List<QueryViews.PointView> issueTrend = List.of();
            if (index == 0) {
                // 单问题趋势：只给排名第一的问题做下钻（每个问题一次查询，全量下钻会打爆）
                MetricModels.MetricComputation single = metricService.compute(context,
                        new MetricService.MetricRequest(List.of("T", "N"), List.of(tag.tagId()), "day", true,
                                false));
                issueTrend = single.points().stream().map(QueryReadService::pointView).toList();
            }
            MetricModels.TagBucket before = previousTags.get(tag.tagId());
            Long beforeTotal = before == null ? null : before.total();
            Long beforeNegative = before == null ? null : before.negative();
            Double beforeRate = before == null ? null : MetricService.ratio(before.negative(), before.total());
            issueViews.add(new QueryViews.IssueView(tag.tagId(), tag.name(), tag.path(), tag.total(),
                    tag.negative(), MetricService.ratio(tag.negative(), tag.total()), issueTrend,
                    beforeTotal, beforeNegative, beforeRate,
                    beforeTotal == null ? null : tag.total() - beforeTotal,
                    beforeNegative == null ? null : tag.negative() - beforeNegative));
            index++;
        }
        QueryViews.QualityView quality = new QueryViews.QualityView(current.snapshot().tagCoverage(), issueViews);

        List<QueryViews.PlatformView> platforms = new ArrayList<>();
        long platformTotal = current.platforms().stream().mapToLong(MetricModels.PlatformBucket::total).sum();
        java.util.Map<String, MetricModels.PlatformBucket> previousPlatforms = new java.util.LinkedHashMap<>();
        previous.platforms().forEach(item -> previousPlatforms.put(item.platform(), item));
        for (MetricModels.PlatformBucket platform : current.platforms()) {
            MetricModels.PlatformBucket before = previousPlatforms.get(platform.platform());
            Double rate = MetricService.ratio(platform.negative(), platform.total());
            Double beforeRate = before == null ? null : MetricService.ratio(before.negative(), before.total());
            Double delta = rate == null || beforeRate == null ? null : Math.round((rate - beforeRate) * 100d) / 100d;
            platforms.add(new QueryViews.PlatformView(platform.platform(), platform.total(), platform.negative(),
                    rate, MetricService.ratio(platform.total(), platformTotal),
                    before == null ? null : before.total(), before == null ? null : before.negative(),
                    beforeRate, delta, platformCompareStatus(platform, before)));
        }

        // 全部商品范围：第二块改「商品表现排行」，不再用范围内首个 sku 当同类基准
        boolean globalScope = request.allProducts();
        List<QueryViews.PeerView> peers = new ArrayList<>();
        if (globalScope) {
            // 全局模式不填 peers：本块由 productRanking 承担，混着给会让前端两套表格抢同一块位置
        } else if (context.scope().skus().size() > 1) {
            // 系列/SPU 范围内：同级就是 scope 里的 sku，桶里没有的给 null（不造 0）
            java.util.Map<String, MetricModels.SkuBucket> bySku = new java.util.LinkedHashMap<>();
            current.skus().forEach(bucket -> bySku.put(bucket.sku(), bucket));
            for (String sku : context.scope().skus()) {
                MetricModels.SkuBucket bucket = bySku.get(sku);
                peers.add(bucket == null
                        ? new QueryViews.PeerView(sku, null, null, null, false)
                        : new QueryViews.PeerView(sku, bucket.total(), bucket.negative(),
                        MetricService.ratio(bucket.negative(), bucket.total()), false));
            }
        } else if (context.scope().singleSku()) {
            for (ProductResolution.SkuView peer : productService.peers(context.scope().skus().get(0))) {
                peers.add(new QueryViews.PeerView(peer.sku(), null, null, null, peer.historical()));
            }
        }

        QueryViews.BaselineView baseline = baseline(previous);
        List<QueryViews.DeltaView> deltas = deltas(current, previous);
        List<QueryViews.ChangeView> changes = changes(deltas, issueViews);

        QueryViews.RiskView risk = risk();
        QueryViews.ReadinessView readiness = readiness(context, current, previous);

        return new QueryViews.TopicBundle(context.requestId(), context.scope().datasetKey(),
                QueryReadService.scope(context), QueryViews.ResolutionView.of(opened.resolution()),
                current.dataStatus().name(), current.reasons(), QueryViews.IndexView.of(context.searchView()),
                new QueryViews.VersionsView(context.metricContractVersion(), context.policyVersion()),
                core, trend, sentiment, quality, platforms, peers, risk, readiness,
                baseline, deltas, changes, request.scopeModeName(),
                globalScope ? ranking(current, previous) : null);
    }

    // ------------------------------------------------------------------ 商品表现排行

    /** 排行里「两期都够样本」的门槛：与平台对比同一档（< 10 条只标样本不足，不下结论）。 */
    private static final long RANKING_MIN_SAMPLE = 10L;

    /** 与 {@code MetricService} 里 bySku 的 terms size 保持一致：桶到这个数就说明可能被截断。 */
    private static final int SKU_BUCKET_LIMIT = 50;

    /**
     * 商品表现排行：用同一份 sku 桶（当前/上期各一次聚合，不逐 sku 循环查）算负面增量。
     *
     * <p>排序规则要能解释：
     * <ol>
     *   <li>两期都够样本的商品才算「可比较」，按负面增量（本期−上期）降序；</li>
     *   <li>其余（上期无桶 / 上期 0 条 / 任一期 < 10 条）排在后面，并按 compareStatus 写明原因；</li>
     *   <li>一个可比较的都没有时，只能按本期负面量排序，并标 {@code CURRENT_ONLY}——
     *       这时不能对外说「这个商品变差了」。</li>
     * </ol>
     */
    private QueryViews.ProductRankingView ranking(MetricModels.MetricComputation current,
                                                  MetricModels.MetricComputation previous) {
        java.util.Map<String, MetricModels.SkuBucket> before = new java.util.LinkedHashMap<>();
        previous.skus().forEach(bucket -> before.put(bucket.sku(), bucket));

        List<QueryViews.RankingRowView> deltaRows = new ArrayList<>();
        List<QueryViews.RankingRowView> otherRows = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (MetricModels.SkuBucket bucket : current.skus()) {
            seen.add(bucket.sku());
            MetricModels.SkuBucket prev = before.get(bucket.sku());
            String status = rankingCompareStatus(bucket, prev);
            Long prevTotal = prev == null ? null : prev.total();
            Long prevNegative = prev == null ? null : prev.negative();
            Long delta = "OK".equals(status) ? bucket.negative() - prevNegative : null;
            QueryViews.RankingRowView row = new QueryViews.RankingRowView(bucket.sku(), bucket.total(),
                    bucket.negative(), MetricService.ratio(bucket.negative(), bucket.total()),
                    prevTotal, prevNegative, delta, status);
            ("OK".equals(status) ? deltaRows : otherRows).add(row);
        }
        // 上期有、本期掉出桶的商品也要出现（可能正是「问题消失」的那个），本期按 0 显示但状态说明
        for (MetricModels.SkuBucket prev : previous.skus()) {
            if (seen.contains(prev.sku())) {
                continue;
            }
            otherRows.add(new QueryViews.RankingRowView(prev.sku(), null, null, null, prev.total(),
                    prev.negative(), null, "NO_CURRENT"));
        }

        deltaRows.sort((a, b) -> Long.compare(b.negativeDelta(), a.negativeDelta()));
        otherRows.sort((a, b) -> Long.compare(b.negative() == null ? -1 : b.negative(),
                a.negative() == null ? -1 : a.negative()));

        List<QueryViews.RankingRowView> rows = new ArrayList<>(deltaRows);
        rows.addAll(otherRows);
        boolean truncated = current.skus().size() >= SKU_BUCKET_LIMIT;
        String mode = deltaRows.isEmpty() ? "CURRENT_ONLY" : "DELTA";
        String note = mode.equals("DELTA")
                ? "按可比较的负面增量降序（两期各至少 " + RANKING_MIN_SAMPLE + " 条评论）；样本不足的商品排在后面并标注原因"
                : "上期没有可比较的基数，只能按本期负面量排序，不能据此判断「变差」";
        if (truncated) {
            note = note + "；商品聚合达到 " + SKU_BUCKET_LIMIT + " 个桶上限，排行可能漏商品，请用单品范围核对";
        }
        return new QueryViews.ProductRankingView(mode, truncated, note, rows);
    }

    /** 排行比较状态：上期没有桶 ≠ 上期 0 条 ≠ 样本不足。 */
    private String rankingCompareStatus(MetricModels.SkuBucket current, MetricModels.SkuBucket before) {
        if (before == null) {
            return "NO_BASELINE";
        }
        if (before.total() == 0L) {
            return "ZERO";
        }
        if (current.total() < RANKING_MIN_SAMPLE || before.total() < RANKING_MIN_SAMPLE) {
            return "LOW_SAMPLE";
        }
        return "OK";
    }

    // ------------------------------------------------------------------ 两期比较

    /** 指标比较口径：方向决定「变差算成立」，单位决定差值怎么显示。 */
    private record MetricSpec(MetricContract.MetricId id, String label,
                              MetricPolicy.Direction direction, String unit, String evidenceMetric) {
    }

    private static final List<MetricSpec> COMPARED = List.of(
            new MetricSpec(MetricContract.MetricId.PSI, "情感指数 PSI", MetricPolicy.Direction.DOWN, "pp", "PSI"),
            new MetricSpec(MetricContract.MetricId.T, "有效评论", MetricPolicy.Direction.ANY, "条", "T"),
            new MetricSpec(MetricContract.MetricId.N, "确认负面", MetricPolicy.Direction.UP, "条", "N"),
            new MetricSpec(MetricContract.MetricId.RATIO_N_T, "负面占比", MetricPolicy.Direction.UP, "pp", "N/T"));

    /**
     * 上期基线：日期取上一周期的实际自然日（与本期等长），状态区分
     * UNAVAILABLE（查不了）/ ZERO（上期 0 条）/ OK，避免拿 0 条上期算出「100% 暴涨」。
     */
    private QueryViews.BaselineView baseline(MetricModels.MetricComputation previous) {
        QueryTimeRange range = previous.context().scope().range();
        MetricModels.MetricSnapshot snapshot = previous.snapshot();
        String status;
        List<String> reasons = new ArrayList<>(previous.reasons());
        if (previous.dataStatus() != QueryDataStatus.OK) {
            status = "UNAVAILABLE";
            reasons.add("上一周期查询状态 " + previous.dataStatus().name() + "，本期变化不可比");
        } else if (snapshot.total() == 0L) {
            status = "ZERO";
            reasons.add("上一周期没有有效评论，只显示本期值");
        } else {
            status = "OK";
        }
        MetricModels.MetricValue psi = previous.value(MetricContract.MetricId.PSI);
        return new QueryViews.BaselineView(range.fromInclusive().toLocalDate().toString(),
                range.toExclusive().minusDays(1).toLocalDate().toString(), range.days(),
                snapshot.total(), snapshot.negative(),
                MetricService.ratio(snapshot.negative(), snapshot.total()),
                psiValue(psi), psiStatus(psi), status, reasons);
    }

    /**
     * 四项两期变化：状态与原因直接取 {@link MetricPolicy}，样本量与覆盖率不足时是
     * UNDETERMINED，不可能是 FALSE（「证明不了」≠「没变化」）。
     */
    private List<QueryViews.DeltaView> deltas(MetricModels.MetricComputation current,
                                              MetricModels.MetricComputation previous) {
        List<QueryViews.DeltaView> views = new ArrayList<>();
        Double coverage = current.snapshot().sentimentCoverage();
        for (MetricSpec spec : COMPARED) {
            MetricModels.MetricValue now = current.value(spec.id());
            MetricModels.MetricValue before = previous.value(spec.id());
            Double nowValue = spec.id() == MetricContract.MetricId.PSI ? psiValue(now) : now.value();
            Double beforeValue = spec.id() == MetricContract.MetricId.PSI ? psiValue(before) : before.value();
            MetricPolicy.PolicyVerdict verdict = metricPolicy.evaluate(
                    new MetricPolicy.PolicyInput(spec.id(), nowValue, beforeValue,
                            current.snapshot().total(), coverage, now.status(), before.status(),
                            previous.snapshot().total()),
                    spec.direction());
            views.add(new QueryViews.DeltaView(spec.id().id(), spec.label(), nowValue, beforeValue,
                    verdict.delta(), spec.unit(), spec.direction().name(), verdict.verdict().name(),
                    current.snapshot().total(), verdict.reasons()));
        }
        return views;
    }

    /**
     * 重点变化：只挑策略判定 TRUE 的项。{@code driver} 只在两期标签分布同源、且能算出
     * 同一 tagId 的负面增量时才填，否则留空——不能凭一张 TopN 猜「主要来自某问题」。
     */
    private List<QueryViews.ChangeView> changes(List<QueryViews.DeltaView> deltas,
                                                List<QueryViews.IssueView> issues) {
        QueryViews.IssueView driver = null;
        for (QueryViews.IssueView issue : issues) {
            if (issue.negativeDelta() != null && issue.negativeDelta() > 0
                    && (driver == null || issue.negativeDelta() > driver.negativeDelta())) {
                driver = issue;
            }
        }
        List<QueryViews.ChangeView> changes = new ArrayList<>();
        for (QueryViews.DeltaView delta : deltas) {
            if (!"TRUE".equals(delta.verdict())) {
                continue;
            }
            String driverText = null;
            if (driver != null && ("N".equals(delta.metricId()) || "N/T".equals(delta.metricId()))) {
                driverText = "主要来自 " + driver.name() + "（负面 +" + driver.negativeDelta() + "）";
            }
            changes.add(new QueryViews.ChangeView(delta.metricId(), delta.label(), delta.direction(),
                    delta.current(), delta.previous(), delta.delta(), delta.unit(), delta.sample(),
                    driverText, delta.reasons()));
        }
        return changes;
    }

    /** 平台两期比较：上期该平台没有桶就不能算「0 条」——可能是换了平台，也可能是没覆盖。 */
    private String platformCompareStatus(MetricModels.PlatformBucket current, MetricModels.PlatformBucket before) {
        if (before == null) {
            return "NO_BASELINE";
        }
        if (before.total() == 0L) {
            return "ZERO";
        }
        // 平台是跨平台对比的小样本重灾区：任一期不足 10 条就只标「样本不足」，不给变化下结论
        if (current.total() < 10L || before.total() < 10L) {
            return "LOW_SAMPLE";
        }
        return "OK";
    }

    // ------------------------------------------------------------------ 内部

    private QueryViews.RiskView risk() {
        com.xiaomi.eagle.service.AlertService alertService = alertProvider.getIfAvailable();
        if (alertService == null) {
            return new QueryViews.RiskView(0L, List.of(), "AlertService 不可用（只读入口未装配）");
        }
        try {
            long pending = alertService.pendingCount();
            List<?> recent = alertService.records("NEW", 1, 5).getRecords();
            return new QueryViews.RiskView(pending, recent, "AlertService.records（只读，不触发扫描）");
        } catch (RuntimeException e) {
            return new QueryViews.RiskView(0L, List.of(), "预警只读查询失败：" + e.getMessage());
        }
    }

    private QueryViews.ReadinessView readiness(QueryContext context, MetricModels.MetricComputation current,
                                               MetricModels.MetricComputation previous) {
        String state;
        String revision;
        String checkedAt = null;
        List<String> reasons = new ArrayList<>();
        try {
            OfficialReadinessService service = readinessProvider.getIfAvailable();
            if (service == null) {
                state = "UNKNOWN";
                revision = null;
                reasons.add("官方就绪服务未装配，不能证明范围完整");
            } else {
                OfficialReadinessView view = service.check(context.scope().datasetKey());
                state = view.state().name();
                revision = view.revision();
                checkedAt = view.checkedAt() == null ? null : view.checkedAt().toString();
                view.reasons().forEach(reason -> reasons.add(reason.code() + ":" + reason.message()));
            }
        } catch (RuntimeException e) {
            state = "UNKNOWN";
            revision = null;
            reasons.add("就绪检查失败（未知，不当作未就绪）：" + e.getMessage());
        }
        MetricPolicy.PolicyVerdict verdict = metricPolicy.evaluateRise(current, previous,
                MetricContract.MetricId.RATIO_N_T);
        boolean eligible = verdict.verdict() != MetricPolicy.Verdict.UNDETERMINED;
        List<String> policyReasons = new ArrayList<>(verdict.reasons());
        reasons.addAll(policyReasons);
        return new QueryViews.ReadinessView(state, revision, checkedAt, eligible, verdict.verdict().name(),
                reasons, current.snapshot().sentimentCoverage(), watermark(current.snapshot()),
                continuousDays(current.points()));
    }

    /** 连续水位：从最后一个有数据的日子往前数连续天数（缺口即断，不跨越）。 */
    private long continuousDays(List<MetricModels.DayPoint> points) {
        long days = 0;
        for (int i = points.size() - 1; i >= 0; i--) {
            if (points.get(i).total() == null) {
                break;
            }
            days++;
        }
        return days;
    }

    /**
     * 情感四项计数：只有 OK/ZERO 才算「有值」；UNKNOWN/FAILED 返回 null（前端显示「—」）。
     *
     * <p>这里绝不用 {@code 0} 兜底：分布算不出来时写 0，看板就会显示「本周没有正面反馈」。
     */
    private Long countOf(MetricModels.MetricComputation computation, MetricContract.MetricId id) {
        MetricModels.MetricValue value = computation == null ? null : computation.value(id);
        if (value == null || !value.status().usable()) {
            return null;
        }
        return value.count();
    }

    /**
     * PSI 只有 OK 才给数：ZERO（P+N=0，全中性/全未确认/无评论）→ null（前端 N/A），
     * UNKNOWN/FAILED → null + 原因。P=N&gt;0 时后端给的就是 0.0，这里不能把它过滤成 null。
     */
    private Double psiValue(MetricModels.MetricValue value) {
        if (value == null || value.status() != MetricStatus.OK) {
            return null;
        }
        return value.value();
    }

    private String psiStatus(MetricModels.MetricValue value) {
        return value == null || value.status() == null ? MetricStatus.UNKNOWN.code() : value.status().code();
    }

    private String psiReason(MetricModels.MetricValue value) {
        if (value == null || value.reason() == null || value.reason().isBlank()) {
            return null;
        }
        return value.reason();
    }

    /** 未确认占比：分子或分母缺一就是 null（不是 0%）。 */
    private Double ratioOrNull(Long numerator, long denominator) {
        if (numerator == null || denominator <= 0L) {
            return null;
        }
        return MetricService.ratio(numerator, denominator);
    }

    /** 与问答 sentimentDistribution.status 同义：四项齐全才 OK，空范围 ZERO，缺项 MISSING。 */
    private String sentimentStatus(Long positive, Long neutral, Long negative, Long unconfirmed, long total) {
        if (positive == null || neutral == null || negative == null || unconfirmed == null) {
            return "MISSING";
        }
        return total == 0L ? "ZERO" : "OK";
    }

    private LocalDateTime watermark(MetricModels.MetricSnapshot snapshot) {
        return snapshot.watermarkEpochMillis() == null ? null
                : LocalDateTime.ofInstant(Instant.ofEpochMilli(snapshot.watermarkEpochMillis()),
                QueryTimeRange.ZONE);
    }
}
