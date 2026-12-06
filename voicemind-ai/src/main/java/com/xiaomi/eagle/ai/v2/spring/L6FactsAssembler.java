package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiFactsAssembler;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * G4 事实装配：L6 指标权威值 + MetricPolicy 的 T002 判定。
 *
 * <p>为什么不能沿用引擎的 metrics：模型/旧引擎返回的数字可能来自别的窗口、别的索引视图或缓存，
 * G4 要核对的是「正文数字是否等于 G2 冻结的那份 QueryContext 下的值」，唯一可信来源是 MetricService。
 * 有 context 时<b>用权威值覆盖</b>同名指标（T/C/N/K + 两个比率），并把允许数字集合整体换成权威值，
 * 这样 numbers 校验比对的是真值而不是引擎自己的说法。
 *
 * <p>旧引擎的「好/中/差」三分类也是契约派生量，但<b>不是</b>用 {@code C - N} / {@code T - C} 推的：
 * C 含已确认中性，T - C 是未确认而不是中评，照旧公式算会把中性算进好评、把未确认算进中评。
 * 现在四项全部来自同一次 ES 聚合的 {@code sentiment} 分桶：
 * <pre>
 *   好评 positive/good = POSITIVE      （sentiment = 1）
 *   中评 neutral/mid   = NEUTRAL       （sentiment = 0，已确认中性）
 *   差评 negative/bad  = NEGATIVE      （sentiment = -1）
 *   未确认             = UNCONFIRMED   （T - C，只用于对账，不算进好评/中评）
 * </pre>
 * 派生量的输入一旦是 UNKNOWN/FAILED，输出写 {@link #UNKNOWN_VALUE} 并在 missingData 里记
 * {@link AnswerGate#CONTRACT_MISSING}，由 gate 判 MISSING 并降级——<b>绝不填 0 冒充</b>。
 * 另外 G4 还要对账：{@code POSITIVE + NEUTRAL + NEGATIVE == C} 且 {@code C + UNCONFIRMED == T}，
 * 不成立说明这批分桶与 C/T 不是同一份数据，记 {@link AnswerGate#CONSISTENCY_FAILED} 并降级。
 * 与旧引擎数值不一致的字段进 {@code metricContractOverride} 清单，便于事后追溯「谁被改了、原值多少」。
 *
 * <p>没有 context 时同样不编数：旧引擎的数字一律置为 unknown（不是可信值），口径版本留空，
 * 由 G4 判 UNVERIFIED 并降级。
 */
@Slf4j
@Component
public class L6FactsAssembler implements AiFactsAssembler {

    /** 无可信范围时必须点名，前端与抓包都靠这句话判断「这份回答没有出处」。 */
    public static final String NO_SCOPE_NOTE = "无可信范围：未冻结 L6 QueryContext，指标取自旧引擎，不能当可信值";

    /** 契约算不出来的字段统一写这个字符串：写 0 会被前端当成「确实是 0」。 */
    public static final String UNKNOWN_VALUE = "unknown";

    /** 引擎声明的取数窗口与 G2 冻结窗口不一致：图表/证据一律不进可信交付。 */
    public static final String SCOPE_MISMATCH_NOTE =
            "图表与证据来自不同的查询窗口，已丢弃：数字与范围以 L6 冻结口径为准";

    /**
     * 本次装配向 L6 索取的指标：三个核心计数 + 完整标签负面 + 情感四项 + 情感指数 PSI + 三条派生比率。
     *
     * <p>Q（指定标签命中）需要 tagIds，装配阶段没有就不请求、也不输出——「没算」与「算了是 0」是两件事。
     */
    private static final List<String> L6_METRIC_IDS = List.of(
            MetricContract.MetricId.T.id(),
            MetricContract.MetricId.C.id(),
            MetricContract.MetricId.N.id(),
            MetricContract.MetricId.K.id(),
            MetricContract.MetricId.POSITIVE.id(),
            MetricContract.MetricId.NEUTRAL.id(),
            MetricContract.MetricId.NEGATIVE.id(),
            MetricContract.MetricId.UNCONFIRMED.id(),
            MetricContract.MetricId.PSI.id(),
            MetricContract.MetricId.RATIO_N_T.id(),
            MetricContract.MetricId.RATIO_N_C.id(),
            MetricContract.MetricId.RATIO_P_C.id());

    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final ConditionalTriggerGate conditionalGate;

    public L6FactsAssembler(MetricService metricService, MetricPolicy metricPolicy,
                            ConditionalTriggerGate conditionalGate) {
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.conditionalGate = conditionalGate;
    }

    @Override
    public AiV2Models.TrustedFacts assemble(AiV2Models.PinnedRoute route, AiV2Models.EngineAnswer answer,
                                            AiExecutionState state, AiRunContext context) {
        Map<String, Object> metrics = new LinkedHashMap<>(answer.metrics());
        List<Map<String, Object>> l6Charts = List.of();
        List<String> missing = new ArrayList<>(answer.missingData());
        Set<String> allowed = new LinkedHashSet<>(answer.allowedNumbers());
        List<AiV2Models.ConditionalOutcome> conditionals = new ArrayList<>(answer.conditionals());
        List<Map<String, Object>> overrides = new ArrayList<>();
        String metricContractVersion = answer.metricContractVersion();
        String policyVersion = route == null ? null : route.policyVersion();
        String resultVersion = answer.resultVersion();

        if (route != null && route.pinnedContext()) {
            metricContractVersion = route.metricContractVersion();
            try {
                MetricService.MetricRequest request = l6Request();
                // 如果 G3 已经直连 L6 算出了主指标快照，直接复用同一次聚合结果，避免重复查 ES。
                MetricModels.MetricComputation current = (state != null && state.primaryComputation() != null)
                        ? state.primaryComputation()
                        : metricService.compute(route.context(), request);
                // 权威值覆盖 + 允许数字集合重建：引擎自己的数字从此不再参与校验
                overrideMetrics(metrics, allowed, current, overrides, missing);
                resultVersion = current.snapshot().resultVersion();
                // 仅非直连 L6 的旧引擎产物才检查自报数字是否与 L6 冲突
                if ((state == null || !state.usedL6Direct()) && engineNumbersDisagree(answer.metrics(), metrics)) {
                    missing.add(AnswerGate.ENGINE_SCOPE_STALE);
                }
                // 图表直接用这次 L6 计算的逐日点：与指标同一次查询、同一个 resultVersion，
                // 不需要再信任旧引擎另算一条曲线。
                l6Charts = dailyCharts(current);
                if (needsConditional(route)) {
                    AiV2Models.ConditionalOutcome existingT002 = state == null ? null : state.conditionals().stream()
                            .filter(item -> AiV2Models.ConditionalOutcome.RULE_T002.equals(item.ruleId()))
                            .findFirst().orElse(null);
                    AiV2Models.ConditionalOutcome outcome = existingT002 != null
                            ? existingT002
                            : evaluateT002(route, request, current, state);
                    conditionals.removeIf(item -> AiV2Models.ConditionalOutcome.RULE_T002.equals(item.ruleId()));
                    conditionals.add(outcome);
                }
            } catch (RuntimeException e) {
                log.warn("ai.v2 metrics unavailable requestId={} type={} msg={}", route.requestId(),
                        e.getClass().getSimpleName(), e.getMessage());
                missing.add("指标取数失败：" + e.getClass().getSimpleName());
                // 取数失败等于没有权威值：旧引擎的数字同样不能留在 trusted 里
                maskUnverified(metrics, allowed);
                if (needsConditional(route)) {
                    conditionals.removeIf(item -> AiV2Models.ConditionalOutcome.RULE_T002.equals(item.ruleId()));
                    conditionals.add(new AiV2Models.ConditionalOutcome(
                            AiV2Models.ConditionalOutcome.RULE_T002,
                            AiV2Models.ConditionalOutcome.UNDETERMINED,
                            "指标不可用，无法判定条件是否触发", policyVersion, List.of()));
                }
            }
        } else {
            // 无 context：不静默放行。旧引擎数字置 unknown，口径版本保持空，GateReport 记 metric-contract:UNVERIFIED
            maskUnverified(metrics, allowed);
            missing.add(NO_SCOPE_NOTE);
        }

        // 窗口一致时，L6 逐日点和引擎已经算好的迷你图一起交付（若引擎已直接来自 L6，避免重复放 l6-daily）。
        List<Map<String, Object>> charts = new ArrayList<>(l6Charts);
        for (Map<String, Object> chart : answer.chartSeries()) {
            if (!l6Charts.isEmpty() && chart != null && "l6-daily".equals(chart.get("key"))) {
                continue;
            }
            charts.add(chart);
        }
        List<String> evidence = answer.evidenceIds();
        boolean stale = missing.contains(AnswerGate.ENGINE_SCOPE_STALE);
        if (route != null && route.intent() != null && route.intent().startDate() != null) {
            boolean aligned = java.util.Objects.equals(answer.scopeFrom(), route.intent().startDate())
                    && java.util.Objects.equals(answer.scopeTo(), route.intent().endDate());
            if (!aligned || stale) {
                // 只在「确实丢了东西」时记缺项：本来就没有图表却写「已丢弃」，会让用户以为丢了数据
                if (!evidence.isEmpty() || (l6Charts.isEmpty() && !answer.chartSeries().isEmpty())) {
                    missing.add(SCOPE_MISMATCH_NOTE);
                }
                // 对不上的引擎图丢掉；L6 逐日点来自同一次冻结查询，可以留
                charts = new ArrayList<>(l6Charts);
                evidence = List.of();
            }
        }

        return new AiV2Models.TrustedFacts(route, metrics, charts, evidence,
                answer.taskIds(), allowed, conditionals, dedupe(missing), metricContractVersion,
                policyVersion, resultVersion, overrides);
    }

    /** L6 逐日点 → 前端图表用的序列（无逐日点时返回空，不造点）。 */
    private List<Map<String, Object>> dailyCharts(MetricModels.MetricComputation current) {
        if (current == null || current.points() == null || current.points().isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> points = new ArrayList<>();
        for (MetricModels.DayPoint point : current.points()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", point.date() == null ? null : point.date().toString());
            item.put("total", point.total());
            item.put("negative", point.negative());
            points.add(item);
        }
        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("type", "line");
        chart.put("key", "l6-daily");
        chart.put("title", "逐日评论量（L6 同范围口径）");
        chart.put("points", points);
        chart.put("resultVersion", current.snapshot() == null ? null : current.snapshot().resultVersion());
        return List.of(chart);
    }

    /** 引擎自报的条数与权威值不一致：任一关键指标对不上就当整段不可信（不做「部分采信」）。 */
    private boolean engineNumbersDisagree(Map<String, Object> engine, Map<String, Object> authoritative) {
        for (String key : List.of("T", "totalComments")) {
            Object self = engine.get(key);
            Object fact = authoritative.get(key);
            if (self == null || fact == null) {
                continue;
            }
            if (!String.valueOf(self).equals(String.valueOf(fact))) {
                return true;
            }
        }
        return false;
    }

    /** 装配阶段固定要的指标集合；不用 core() 是因为 K 不在默认口径里，缺了就会被当成「契约没有」。 */
    private MetricService.MetricRequest l6Request() {
        return new MetricService.MetricRequest(L6_METRIC_IDS, List.of(), "day", true, false);
    }

    private boolean needsConditional(AiV2Models.PinnedRoute route) {
        if (route.intent() == null) {
            return false;
        }
        String task = route.intent().task() == null ? "" : route.intent().task().toUpperCase();
        return route.intent().conditional() || "TREND".equals(task) || "ALERT_FOLLOW".equals(task);
    }

    /** T002 只在这里判：MetricPolicy 判 TRUE 且 G3 放行才执行，其余两态带原因返回。 */
    private AiV2Models.ConditionalOutcome evaluateT002(AiV2Models.PinnedRoute route,
                                                       MetricService.MetricRequest request,
                                                       MetricModels.MetricComputation current,
                                                       AiExecutionState state) {
        MetricModels.MetricComputation previous = metricService.previous(route.context(), request);
        MetricPolicy.PolicyVerdict verdict = metricPolicy.evaluateRise(current, previous,
                MetricContract.MetricId.RATIO_N_C);
        ConditionalTriggerGate.Truth truth = switch (verdict.verdict()) {
            case TRUE -> ConditionalTriggerGate.Truth.TRUE;
            case FALSE -> ConditionalTriggerGate.Truth.FALSE;
            default -> ConditionalTriggerGate.Truth.UNDETERMINED;
        };
        return conditionalGate.decide(AiV2Models.ConditionalOutcome.RULE_T002, truth, metricPolicy.version(),
                verdict.reasons(), state, "t002:" + route.fingerprint());
    }

    /**
     * 用 MetricService 的结果覆盖引擎指标，并重建「正文允许出现的数字」。
     *
     * <p>对外同时给机器键（T/C/N/K/RATIO_N_T/RATIO_N_C，与 L6 口径一一对应）、旧名称兼容键
     * （totalComments/badCount/goodCount/midCount…）和新增的情感计数键（positiveCount/neutralCount）。
     * 旧名称的值必须与新契约一致，否则又会出现「T=1 与 goodCount=0 同时返回」的矛盾。
     *
     * <p>契约给不出数的字段写 {@link #UNKNOWN_VALUE} 并记 MISSING，绝不写 0。
     * 与旧引擎数值不同的字段连原值一起记进 {@code overrides}，供追溯。
     */
    private void overrideMetrics(Map<String, Object> metrics, Set<String> allowed,
                                 MetricModels.MetricComputation computation,
                                 List<Map<String, Object>> overrides, List<String> missing) {
        Long total = count(computation, MetricContract.MetricId.T);
        Long confirmed = count(computation, MetricContract.MetricId.C);
        Long negative = count(computation, MetricContract.MetricId.N);
        Long completeTagNegative = count(computation, MetricContract.MetricId.K);
        Long positiveCount = count(computation, MetricContract.MetricId.POSITIVE);
        Long neutralCount = count(computation, MetricContract.MetricId.NEUTRAL);
        Long negativeCount = count(computation, MetricContract.MetricId.NEGATIVE);
        Long unconfirmedCount = count(computation, MetricContract.MetricId.UNCONFIRMED);

        Object totalValue = authoritativeCount(computation, MetricContract.MetricId.T, total,
                "totalComments/sampleTotal", missing);
        Object confirmedValue = authoritativeCount(computation, MetricContract.MetricId.C, confirmed,
                "confirmedComments", missing);
        Object negativeValue = authoritativeCount(computation, MetricContract.MetricId.N, negative,
                "negativeComments", missing);

        // 情感四项直接取同一次聚合的分桶：好评/中评/差评不再是 C-N、T-C 的代数结果
        Object positive = authoritativeCount(computation, MetricContract.MetricId.POSITIVE, positiveCount,
                "goodCount/positiveCount", missing);
        Object neutral = authoritativeCount(computation, MetricContract.MetricId.NEUTRAL, neutralCount,
                "midCount/neutralCount", missing);
        Object negativeDist = authoritativeCount(computation, MetricContract.MetricId.NEGATIVE, negativeCount,
                "badCount/negativeCount", missing);
        Object unconfirmed = authoritativeCount(computation, MetricContract.MetricId.UNCONFIRMED, unconfirmedCount,
                "unconfirmedCount/sentimentDistribution.unconfirmed", missing);

        Object ratioNT = authoritativeRatio(computation, MetricContract.MetricId.RATIO_N_T, missing);
        Object ratioNC = authoritativeRatio(computation, MetricContract.MetricId.RATIO_N_C, missing);
        Object ratioPC = authoritativeRatio(computation, MetricContract.MetricId.RATIO_P_C, missing);
        // PSI 与看板同一口径：(P−N)/(P+N)×100；P+N=0 给 null（N/A），缺聚合给 unknown
        Object psi = authoritativeIndex(computation, MetricContract.MetricId.PSI, missing);

        // G4 不变量：三项已确认分布必须与 C 对账，C + 未确认必须与 T 对账
        List<String> conflicts = consistencyConflicts(total, confirmed, positiveCount, neutralCount,
                negativeCount, unconfirmedCount);
        missing.addAll(conflicts);
        if (!conflicts.isEmpty()) {
            // 对账不通过时分布整块作废：C 与分桶不是同一份数据，任何一项单独给数都可能误导
            positive = UNKNOWN_VALUE;
            neutral = UNKNOWN_VALUE;
            negativeDist = UNKNOWN_VALUE;
            unconfirmed = UNKNOWN_VALUE;
            ratioPC = UNKNOWN_VALUE;
            psi = UNKNOWN_VALUE;
        }
        Map<String, Object> distribution = sentimentBlock(positive, neutral, negativeDist, unconfirmed,
                totalValue, confirmedValue, ratioPC, computation, conflicts.isEmpty());

        Map<String, Object> authoritative = new LinkedHashMap<>();
        authoritative.put(MetricContract.MetricId.T.name(), totalValue);
        authoritative.put("totalComments", totalValue);
        authoritative.put("sampleTotal", totalValue);
        authoritative.put(MetricContract.MetricId.C.name(), confirmedValue);
        authoritative.put("confirmedComments", confirmedValue);
        authoritative.put(MetricContract.MetricId.N.name(), negativeValue);
        authoritative.put("negativeComments", negativeValue);
        // K 只有契约给得出时才写：给不出就不输出（不是 0），也不算「缺项」——它不参与情感三分类
        if (completeTagNegative != null) {
            authoritative.put(MetricContract.MetricId.K.name(), completeTagNegative);
        }
        authoritative.put(MetricContract.MetricId.POSITIVE.name(), positive);
        authoritative.put(MetricContract.MetricId.NEUTRAL.name(), neutral);
        authoritative.put(MetricContract.MetricId.NEGATIVE.name(), negativeDist);
        authoritative.put(MetricContract.MetricId.UNCONFIRMED.name(), unconfirmed);
        // 旧名称兼容键：值必须与新指标同源同值，前端读哪个都是同一份分布
        authoritative.put("goodCount", positive);
        authoritative.put("positiveCount", positive);
        authoritative.put("midCount", neutral);
        authoritative.put("neutralCount", neutral);
        authoritative.put("badCount", negativeDist);
        authoritative.put("negativeCount", negativeDist);
        authoritative.put("unconfirmedCount", unconfirmed);
        authoritative.put("sentimentDistribution", distribution);
        authoritative.put(MetricContract.MetricId.RATIO_N_T.name(), ratioNT);
        authoritative.put("negativeRatio", ratioNT);
        authoritative.put(MetricContract.MetricId.RATIO_N_C.name(), ratioNC);
        authoritative.put("negativeOfConfirmed", ratioNC);
        authoritative.put(MetricContract.MetricId.RATIO_P_C.name(), ratioPC);
        authoritative.put("positiveOfConfirmed", ratioPC);
        authoritative.put(MetricContract.MetricId.PSI.name(), psi);
        // 旧字段名 psi 与契约 PSI 同源同值：问答正文引用的 psi 与看板首排卡必须是同一个数
        authoritative.put("psi", psi);

        // 旧引擎独有的数值字段（badRate/goodRate…）没有契约来源：置 unknown 并留痕，不能继续以可信值出现
        List<String> legacyOnly = new ArrayList<>();
        for (String field : metrics.keySet()) {
            if (!authoritative.containsKey(field)) {
                legacyOnly.add(field);
            }
        }

        for (Map.Entry<String, Object> entry : authoritative.entrySet()) {
            String field = entry.getKey();
            Object next = entry.getValue();
            if (metrics.containsKey(field)) {
                Object previous = metrics.get(field);
                if (sameValue(previous, next)) {
                    continue;
                }
                overrides.add(overrideEntry(field, metricIdOf(field), previous, next, "REPLACED"));
            }
            metrics.put(field, next);
        }
        for (String field : legacyOnly) {
            Object previous = metrics.get(field);
            if (previous == null || UNKNOWN_VALUE.equals(previous)) {
                continue;
            }
            if (previous instanceof Number || previous instanceof String) {
                overrides.add(overrideEntry(field, null, previous, UNKNOWN_VALUE, "MASKED_NO_CONTRACT_FIELD"));
                metrics.put(field, UNKNOWN_VALUE);
            }
        }

        // 允许数字集合整体换成权威值：引擎自己的数字不再「自带通行证」
        allowed.clear();
        for (Object value : authoritative.values()) {
            addAllowed(allowed, value);
        }
        for (Map<String, Object> series : answerSeries(computation)) {
            series.values().forEach(value -> addAllowed(allowed, value));
        }
    }

    /**
     * G4 情感分布不变量：同一范围下三项已确认分布必须加回到 C，C + 未确认必须加回到 T。
     *
     * <p>允许不校的情况只有两种：<b>0</b>（范围确实是空的）与 <b>UNKNOWN</b>（缺项已经由
     * CONTRACT_MISSING 记过，这里再报一次只会掩盖真正的原因）。
     */
    private List<String> consistencyConflicts(Long total, Long confirmed, Long positive, Long neutral,
                                              Long negative, Long unconfirmed) {
        List<String> conflicts = new ArrayList<>();
        if (confirmed == null || positive == null || neutral == null || negative == null) {
            return conflicts;
        }
        long confirmedSum = positive + neutral + negative;
        if (confirmed > 0L && confirmedSum != confirmed) {
            conflicts.add(AnswerGate.CONSISTENCY_FAILED + "：POSITIVE+NEUTRAL+NEGATIVE=" + confirmedSum
                    + " ≠ C=" + confirmed);
        }
        if (total == null || unconfirmed == null) {
            return conflicts;
        }
        if (confirmed + unconfirmed != total) {
            conflicts.add(AnswerGate.CONSISTENCY_FAILED + "：C+UNCONFIRMED=" + (confirmed + unconfirmed)
                    + " ≠ T=" + total);
        }
        return conflicts;
    }

    /**
     * 回答体里的 {@code sentimentDistribution} 块：五项计数 + 正面率 + 两把版本号。
     *
     * <p>对账不通过时整块的数字置 unknown（status=INCONSISTENT）：分桶与 C/T 不是同一份数据时，
     * 任何一项单独拿出来都可能是错的，宁可整块不给数。
     */
    private Map<String, Object> sentimentBlock(Object positive, Object neutral, Object negative,
                                               Object unconfirmed, Object totalValue, Object confirmedValue,
                                               Object positiveRatio, MetricModels.MetricComputation computation,
                                               boolean consistent) {
        Object p = positive;
        Object n = neutral;
        Object d = negative;
        Object u = unconfirmed;
        Object ratio = positiveRatio;
        String status;
        if (!consistent) {
            p = UNKNOWN_VALUE;
            n = UNKNOWN_VALUE;
            d = UNKNOWN_VALUE;
            u = UNKNOWN_VALUE;
            ratio = UNKNOWN_VALUE;
            status = "INCONSISTENT";
        } else if (UNKNOWN_VALUE.equals(p) || UNKNOWN_VALUE.equals(n)
                || UNKNOWN_VALUE.equals(d) || UNKNOWN_VALUE.equals(u)) {
            status = "MISSING";
        } else if (totalValue instanceof Number total && total.longValue() == 0L) {
            status = "ZERO";
        } else {
            status = "OK";
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("status", status);
        block.put("positive", p);
        block.put("neutral", n);
        block.put("negative", d);
        block.put("unconfirmed", u);
        block.put("total", totalValue);
        block.put("confirmed", confirmedValue);
        block.put("positiveOfConfirmed", ratio);
        block.put("metricContractVersion", MetricContract.VERSION);
        block.put("resultVersion", computation.snapshot().resultVersion());
        return block;
    }

    /** 可用（OK/ZERO）才给数；UNKNOWN/FAILED 一律 null，绝不当 0。 */
    private Long count(MetricModels.MetricComputation computation, MetricContract.MetricId id) {
        MetricModels.MetricValue value = computation.value(id);
        return value != null && value.status() != null && value.status().usable() ? value.count() : null;
    }

    /** 计数指标缺失时写 unknown 并记 MISSING（gate 靠前缀识别）。 */
    private Object authoritativeCount(MetricModels.MetricComputation computation, MetricContract.MetricId id,
                                      Long value, String aliases, List<String> missing) {
        if (value != null) {
            return value;
        }
        MetricModels.MetricValue raw = computation.value(id);
        String code = raw == null || raw.status() == null ? MetricStatus.UNKNOWN.code() : raw.status().code();
        missing.add(AnswerGate.CONTRACT_MISSING + id.id() + "=" + code
                + "（" + aliases + " 不可计算，不是 0）");
        return UNKNOWN_VALUE;
    }

    /** 比率只认契约四态：N/A 给 null（不可除），UNKNOWN/FAILED 写 unknown 并记 MISSING。 */
    private Object authoritativeRatio(MetricModels.MetricComputation computation, MetricContract.MetricId id,
                                      List<String> missing) {
        MetricModels.MetricValue value = computation.value(id);
        if (value != null && value.status() == MetricStatus.N_A) {
            return null;
        }
        if (value != null && value.status() != null && value.status().usable()) {
            return value.value();
        }
        String code = value == null || value.status() == null ? MetricStatus.UNKNOWN.code() : value.status().code();
        missing.add(AnswerGate.CONTRACT_MISSING + id.id() + "=" + code + "（比率不可计算，不是 0）");
        return UNKNOWN_VALUE;
    }

    /**
     * 指数型指标（PSI）：OK/ZERO 才算有结论。ZERO 是「P+N=0，分母为零」，值给 null（N/A），
     * 不写 0，也不记 MISSING——这是口径完整但不可判定，不是缺数据。
     * UNKNOWN/FAILED 写 {@link #UNKNOWN_VALUE} 并记 CONTRACT_MISSING。
     */
    private Object authoritativeIndex(MetricModels.MetricComputation computation, MetricContract.MetricId id,
                                      List<String> missing) {
        MetricModels.MetricValue value = computation.value(id);
        if (value != null && value.status() != null && value.status().usable()) {
            return value.value();
        }
        String code = value == null || value.status() == null ? MetricStatus.UNKNOWN.code() : value.status().code();
        missing.add(AnswerGate.CONTRACT_MISSING + id.id() + "=" + code + "（" + id.id()
                + " 不可计算，不是 0）");
        return UNKNOWN_VALUE;
    }

    /** 没有权威值（无 context / 取数失败）：旧引擎数字全部置 unknown，允许数字集合清空。 */
    private void maskUnverified(Map<String, Object> metrics, Set<String> allowed) {
        for (String key : new ArrayList<>(metrics.keySet())) {
            metrics.put(key, UNKNOWN_VALUE);
        }
        allowed.clear();
    }

    private Map<String, Object> overrideEntry(String field, String metricId, Object legacy, Object contract,
                                              String action) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("field", field);
        item.put("metricId", metricId);
        item.put("legacyValue", legacy);
        item.put("contractValue", contract);
        item.put("action", action);
        item.put("metricContractVersion", MetricContract.VERSION);
        return item;
    }

    /** 字段 → 契约指标：追溯时要能看出「改的是口径里的哪一项」。 */
    private String metricIdOf(String field) {
        return switch (field) {
            case "T", "totalComments", "sampleTotal" -> MetricContract.MetricId.T.id();
            case "C", "confirmedComments" -> MetricContract.MetricId.C.id();
            case "N", "negativeComments" -> MetricContract.MetricId.N.id();
            case "K" -> MetricContract.MetricId.K.id();
            case "POSITIVE", "goodCount", "positiveCount" -> MetricContract.MetricId.POSITIVE.id();
            case "NEUTRAL", "midCount", "neutralCount" -> MetricContract.MetricId.NEUTRAL.id();
            case "NEGATIVE", "badCount", "negativeCount" -> MetricContract.MetricId.NEGATIVE.id();
            case "UNCONFIRMED", "unconfirmedCount", "sentimentDistribution" ->
                    MetricContract.MetricId.UNCONFIRMED.id();
            case "N/T", "negativeRatio" -> MetricContract.MetricId.RATIO_N_T.id();
            case "N/C", "negativeOfConfirmed" -> MetricContract.MetricId.RATIO_N_C.id();
            case "P/C", "positiveOfConfirmed" -> MetricContract.MetricId.RATIO_P_C.id();
            case "PSI", "psi" -> MetricContract.MetricId.PSI.id();
            default -> null;
        };
    }

    /** 数值按大小比（Integer 0 与 Long 0L 算同一个数），其余按字符串比。 */
    private boolean sameValue(Object legacy, Object contract) {
        if (legacy == null || contract == null) {
            return legacy == contract;
        }
        if (legacy instanceof Number left && contract instanceof Number right) {
            return Double.compare(left.doubleValue(), right.doubleValue()) == 0;
        }
        return String.valueOf(legacy).equals(String.valueOf(contract));
    }

    /** 图表分桶数字来自同一份上下文，可作为正文点位引用。 */
    private List<Map<String, Object>> answerSeries(MetricModels.MetricComputation computation) {
        List<Map<String, Object>> series = new ArrayList<>();
        for (MetricModels.DayPoint point : computation.points()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("total", point.total());
            item.put("confirmed", point.confirmed());
            item.put("negative", point.negative());
            series.add(item);
        }
        return series;
    }

    private void addAllowed(Set<String> allowed, Object value) {
        if (!(value instanceof Number number)) {
            return;
        }
        allowed.add(AnswerGate.normalizeNumber(String.valueOf(number)));
    }

    private List<String> dedupe(List<String> items) {
        return new ArrayList<>(new LinkedHashSet<>(items));
    }
}
