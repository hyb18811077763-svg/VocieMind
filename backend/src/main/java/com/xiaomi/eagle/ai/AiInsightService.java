package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import com.xiaomi.eagle.platform.ai.PlatformAiFacade;
import com.xiaomi.eagle.repository.AlertRecordRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * AI 分析师：主动产出「今日舆情研判」，并为预警行 / 图表卡生成「AI 解读」。
 *
 * <p>职责边界：
 * <ul>
 *   <li>数字、排序、动作全部由 Java 计算：Top3 走差评率 + 样本优先，动作只能来自规则库；</li>
 *   <li>模型只写 summary / evidence / impact 三段文字，写完还要过数字白名单；</li>
 *   <li>模型关闭、超时、越权写数字时用同一结构的模板回退，演示不挂；</li>
 *   <li>GET 只读缓存，只有显式 generate / explain 才打模型。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiInsightService {

    public static final String DISCLAIMER = "AI 研判，仅供参考 · 模拟数据 · PSI 不含中评。";
    public static final String ADVICE_DISCLAIMER = ActionPlaybookService.ADVICE_DISCLAIMER;

    private static final int TOP_N = 3;
    private static final int MIN_SAMPLE = 20;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final AiDemoService aiDemoService;
    private final BeautyDemoDatasetService datasetService;
    private final StatisticsService statisticsService;
    private final ActionPlaybookService actionPlaybookService;
    private final AiEvidenceAssembler evidenceAssembler;
    private final PlatformAiFacade platformAiFacade;
    private final AiCacheStore cacheStore;
    private final com.xiaomi.eagle.ai.prompt.AiConfigManager configManager;
    private final AlertRecordRepository alertRecordRepository;
    private final ProductRepository productRepository;

    // ------------------------------------------------------------------ 今日研判

    /** GET：只读缓存，不生成、不 scan、不打模型。 */
    public AiDemoModels.DailyInsight getDaily(LocalDate date) {
        ViewModels.DatasetView dataset = datasetService.current();
        LocalDate day = aiDemoService.resolveDay(dataset, date);
        return cacheStore.readDailyInsight(day).orElse(null);
    }

    /**
     * POST：refresh=false 且已有缓存直接返回（cached=true，generatedAt 不变）；
     * refresh=true 才重新取数并覆盖。首页进入不走这里。
     */
    public AiDemoModels.DailyInsight generateDaily(LocalDate date, boolean refresh) {
        ViewModels.DatasetView dataset = datasetService.current();
        LocalDate day = aiDemoService.resolveDay(dataset, date);
        com.xiaomi.eagle.ai.AiGenerationVersion version = cacheStore.currentVersion(configManager.current());
        if (!refresh) {
            AiDemoModels.DailyInsight cached = cacheStore.readDailyInsightReusable(day, version).orElse(null);
            if (cached != null) {
                log.info("ai.insight.cache hit date={} status={}", day, cached.getStatus());
                return cached;
            }
        }
        AiDemoModels.DailyInsight fresh = buildDaily(day);
        cacheStore.saveDailyInsight(day, fresh, version);
        return fresh;
    }

    /** 已生成研判的日期（研判中心历史列表用），只读缓存。 */
    public List<LocalDate> generatedDates() {
        ViewModels.DatasetView dataset = datasetService.current();
        if (dataset == null) {
            return List.of();
        }
        return cacheStore.dailyInsightDates();
    }

    private AiDemoModels.DailyInsight buildDaily(LocalDate day) {
        List<AiDemoModels.SkuStat> stats = aiDemoService.skuStats(day, day);
        List<AiDemoModels.AlertBrief> alerts = aiDemoService.alertsCovering(day, day);
        Map<String, Integer> alertCounts = counts(alerts);

        List<AiDemoModels.SkuStat> ranked = AiToolService.sortForMetric(stats, alertCounts, "badRate");
        ranked = sampleFirst(ranked);
        List<AiDemoModels.InsightSku> topSkus = new ArrayList<>();
        List<AiDemoModels.SkuStat> picked = new ArrayList<>();
        for (AiDemoModels.SkuStat stat : ranked) {
            if (nullSafe(stat.getTotal()) <= 0) {
                continue;
            }
            picked.add(stat);
            if (picked.size() >= TOP_N) {
                break;
            }
        }

        ViewModels.Overview allDay = statisticsService.overview(aiDemoService.range(day, day));
        if (picked.isEmpty()) {
            return AiDemoModels.DailyInsight.builder()
                    .date(day)
                    .summary("该统计日期没有可用的评论数据，这一轮不做推断。")
                    .riskLevel(null)
                    .topSkus(List.of())
                    .actions(List.of())
                    .evidence(null)
                    .impact("")
                    .adviceDisclaimer(null)
                    .disclaimer(DISCLAIMER)
                    .generatedAt(LocalDateTime.now(SHANGHAI))
                    .cached(false)
                    .provider("template")
                    .explanationProvider("java")
                    .status("NO_DATA")
                    .simulated(true)
                    .build();
        }

        AiDemoModels.SkuStat first = picked.get(0);
        ActionPlaybookService.PlaybookResult playbook =
                actionPlaybookService.select(day, day, first.getSku(), null);
        List<AiDemoModels.AnswerAction> actions = playbook.hasActions() ? playbook.actions() : List.of();

        String risk = stricter(aiDemoService.riskLevelOf(allDay.getBadRate(), allDay.getPsi(), null),
                aiDemoService.riskLevelOf(first.getBadRate(), first.getPsi(), alertStatusOf(alerts, first.getSku())));

        List<AiDemoModels.Quote> quotes = aiDemoService.quotes(aiDemoService.skuScope(day, day, first.getSku()));
        List<String> sources = List.of(
                "get_sku_ranking · order=badRateDesc · date=" + day,
                "get_sku_status · sku=" + first.getSku() + " · date=" + day,
                "get_negative_reasons · sku=" + first.getSku() + " · date=" + day,
                "get_action_playbook · 入选 " + actions.size() + " 条动作（规则库）");

        ViewModels.Overview firstOverview = statisticsService.overview(aiDemoService.skuScope(day, day, first.getSku()));
        Map<String, Object> metrics = aiDemoService.metricMap(firstOverview);
        List<ViewModels.FocusPoint> tags = aiDemoService.negativeTags(aiDemoService.skuScope(day, day, first.getSku()), 60);

        for (int i = 0; i < picked.size(); i++) {
            AiDemoModels.SkuStat stat = picked.get(i);
            topSkus.add(AiDemoModels.InsightSku.builder()
                    .rank(i + 1)
                    .sku(stat.getSku())
                    .focus(i == 0)
                    .riskLevel(aiDemoService.riskLevelOf(stat.getBadRate(), stat.getPsi(),
                            alertStatusOf(alerts, stat.getSku())))
                    .totalComments(nullSafe(stat.getTotal()))
                    .goodCount(nullSafe(stat.getGoodCount()))
                    .midCount(nullSafe(stat.getMidCount()))
                    .badCount(nullSafe(stat.getBadCount()))
                    .badRate(stat.getBadRate())
                    .psi(stat.getPsi())
                    .alertCount(alertCounts.getOrDefault(stat.getSku(), 0))
                    .sampleOk(nullSafe(stat.getTotal()) >= MIN_SAMPLE)
                    .reason(i == 0 ? focusReason(first, playbook, tags) : plainReason(stat))
                    .build());
        }

        AiDemoModels.AlertBrief alert = alertOf(alerts, first.getSku());
        String alertStatus = alert == null ? null : alert.getStatus();

        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("date", day.toString());
        facts.put("scope", "该日全盘商品");
        facts.put("overview", aiDemoService.metricMap(allDay));
        facts.put("focusSku", first.getSku());
        facts.put("focusMetrics", metrics);
        facts.put("topSkus", topSkus.stream().map(this::skuFact).toList());
        facts.put("negativeTags", aiDemoService.focusFacts(tags));
        facts.put("tagDispersion", aiDemoService.isDispersion(tags, nullSafe(first.getBadCount())));
        facts.put("alert", alert == null ? Map.of() : Map.of(
                "id", alert.getId(),
                "metricName", alert.getMetricName() == null ? "" : alert.getMetricName(),
                "metricValue", alert.getMetricValue() == null ? 0 : alert.getMetricValue(),
                "threshold", alert.getThreshold() == null ? 0 : alert.getThreshold(),
                "status", alert.getStatus() == null ? "" : alert.getStatus(),
                "message", alert.getMessage() == null ? "" : alert.getMessage()));
        facts.put("actions", actions.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("actionId", a.getActionId());
            m.put("layer", a.getLayer());
            m.put("owner", a.getOwner());
            m.put("priority", a.getPriority());
            m.put("title", a.getTitle());
            m.put("text", a.getText());
            return m;
        }).toList());
        prevFacts(facts, day, first);

        Interpret text = interpret(facts,
                "写今日舆情研判：summary 一段（首句点名优先商品），evidence 4 条，impact 一段。"
                        + "不得改数字、排序或 actionId。",
                day, first.getSku());

        List<AiDemoModels.EvidenceBlock> blockHolder = new ArrayList<>();
        AiDemoModels.EvidenceBlock evidence = evidenceAssembler.build(
                "SKU_STATUS", first.getSku(), day, day, metrics, quotes, sources);
        if (evidence != null) {
            evidence.setPoints(text.evidence() == null ? List.of() : text.evidence());
            evidence.setActionFollowups(playbook.followups());
            evidence.setDisclaimer(ADVICE_DISCLAIMER);
            blockHolder.add(evidence);
        }

        AiDemoModels.DailyInsight insight = AiDemoModels.DailyInsight.builder()
                .date(day)
                .summary(text.summary())
                .riskLevel(risk)
                .topSkus(topSkus)
                .actions(actions)
                .evidence(blockHolder.isEmpty() ? null : blockHolder.get(0))
                .impact(text.impact())
                .adviceDisclaimer(actions.isEmpty() ? null : ADVICE_DISCLAIMER)
                .disclaimer(DISCLAIMER)
                .generatedAt(LocalDateTime.now(SHANGHAI))
                .cached(false)
                .provider(text.provider())
                .explanationProvider(text.provider())
                .status(text.status())
                .modelError(text.error())
                .simulated(true)
                .build();
        log.info("ai.insight generated date={} sku={} status={} provider={} actions={}",
                day, first.getSku(), insight.getStatus(), insight.getProvider(), actions.size());
        return insight;
    }

    // ------------------------------------------------------------------ AI 解读

    /**
     * 预警行 / 图表卡解读。同一 (目标, 日期, chartKey) 命中缓存就不重复打模型。
     *
     * @param targetType ALERT / SKU / CHART
     */
    public AiDemoModels.ExplainResponse explain(String targetType, String targetId, String sku,
                                                LocalDate date, String chartKey, boolean refresh) {
        String type = StringUtils.hasText(targetType)
                ? targetType.trim().toUpperCase(Locale.ROOT) : "SKU";
        if (!Set.of("ALERT", "SKU", "CHART").contains(type)) {
            throw new BusinessException("targetType 只能是 ALERT / SKU / CHART");
        }
        AlertRecord record = null;
        if ("ALERT".equals(type)) {
            if (!StringUtils.hasText(targetId)) {
                throw new BusinessException("targetType=ALERT 时必须传 targetId");
            }
            long id;
            try {
                id = Long.parseLong(targetId.trim());
            } catch (NumberFormatException e) {
                throw new BusinessException("targetId 必须是预警记录 id");
            }
            record = alertRecordRepository.findById(id)
                    .orElseThrow(() -> new BusinessException("未找到预警记录 " + targetId));
        }
        if ("CHART".equals(type) && !StringUtils.hasText(chartKey)) {
            throw new BusinessException("targetType=CHART 时必须传 chartKey");
        }

        ViewModels.DatasetView dataset = datasetService.current();
        LocalDate day = date;
        if (day == null && record != null && record.getWindowEnd() != null) {
            // 预警解读按记录窗口结束日取数，避免拿今天的数字改写历史窗口
            day = record.getWindowEnd();
        }
        day = aiDemoService.resolveDay(dataset, day);

        String resolvedSku = null;
        if ("ALERT".equals(type)) {
            resolvedSku = StringUtils.hasText(sku) ? canonicalSku(sku) : record.getTargetName();
        } else if ("SKU".equals(type)) {
            if (!StringUtils.hasText(sku)) {
                throw new BusinessException("targetType=SKU 时必须传 sku");
            }
            resolvedSku = canonicalSku(sku);
        } else if (StringUtils.hasText(sku)) {
            resolvedSku = canonicalSku(sku);
        }

        String targetKey = "ALERT".equals(type) ? String.valueOf(record.getId())
                : "CHART".equals(type) ? (resolvedSku == null ? "ALL" : resolvedSku) : resolvedSku;
        String key = "CHART".equals(type) ? chartKey : "";
        com.xiaomi.eagle.ai.AiGenerationVersion version = cacheStore.currentVersion(configManager.current());
        if (!refresh) {
            AiDemoModels.ExplainResponse cached = cacheStore.readExplainReusable(type, targetKey, day, key, version).orElse(null);
            if (cached != null) {
                return cached;
            }
        }

        AiDemoModels.ExplainResponse fresh = "CHART".equals(type)
                ? buildChartExplain(key, resolvedSku, day)
                : buildSkuExplain(type, targetId, resolvedSku, day, record);
        cacheStore.saveExplain(type, targetKey, day, key, fresh, version);
        return fresh;
    }

    private AiDemoModels.ExplainResponse buildSkuExplain(String type, String targetId, String sku, LocalDate day,
                                                         AlertRecord record) {
        ViewModels.Overview overview = statisticsService.overview(aiDemoService.skuScope(day, day, sku));
        if (nullSafe(overview.getTotalComments()) == 0) {
            return blankExplain(type, targetId, sku, day,
                    "接口没有给出该对象在 " + day + " 的指标，暂不做解读。", "NO_DATA", null, null);
        }
        ActionPlaybookService.PlaybookResult playbook = actionPlaybookService.select(day, day, sku, null);
        List<AiDemoModels.AnswerAction> actions = playbook.hasActions() ? playbook.actions() : List.of();
        List<ViewModels.FocusPoint> tags = aiDemoService.negativeTags(aiDemoService.skuScope(day, day, sku), 60);
        String alertStatus = record == null ? null : record.getStatus();
        String risk = aiDemoService.riskLevelOf(overview.getBadRate(), overview.getPsi(), alertStatus);

        Map<String, Object> metrics = aiDemoService.metricMap(overview);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("date", day.toString());
        facts.put("sku", sku);
        facts.put("metrics", metrics);
        facts.put("negativeTags", aiDemoService.focusFacts(tags));
        facts.put("tagDispersion", aiDemoService.isDispersion(tags, nullSafe(overview.getBadCount())));
        facts.put("alertLevel", record == null ? null : record.getLevel());
        facts.put("alertStatus", alertStatus);
        facts.put("alertWindow", record == null || record.getWindowStart() == null ? "" :
                record.getWindowStart() + " 至 " + record.getWindowEnd());
        facts.put("snapshot", record != null && StringUtils.hasText(record.getFactSnapshot())
                ? "历史记录保存了触发快照" : "历史记录没有保存完整触发快照");
        facts.put("actions", actions.stream().map(a -> Map.of(
                "actionId", a.getActionId(),
                "layer", a.getLayer(),
                "owner", a.getOwner(),
                "title", a.getTitle())).toList());
        prevFacts(facts, day, null);

        Interpret text = interpret(facts,
                "写这条" + ("ALERT".equals(type) ? "预警" : "商品") + "的 AI 解读：summary 一段（已解决也要写明状态，但风险按指标算），"
                        + "evidence 3 条，impact 一段。不得改数字或 actionId。",
                day, sku);

        List<AiDemoModels.Quote> quotes = aiDemoService.quotes(aiDemoService.skuScope(day, day, sku));
        AiDemoModels.EvidenceBlock evidence = evidenceAssembler.build("SKU_STATUS", sku, day, day, metrics, quotes,
                List.of("get_sku_status · sku=" + sku + " · date=" + day,
                        "get_negative_reasons · sku=" + sku + " · date=" + day,
                        "get_action_playbook · 入选 " + actions.size() + " 条动作（规则库）"));
        if (evidence != null) {
            evidence.setPoints(text.evidence() == null ? List.of() : text.evidence());
            evidence.setActionFollowups(playbook.followups());
            evidence.setDisclaimer(ADVICE_DISCLAIMER);
        }

        return AiDemoModels.ExplainResponse.builder()
                .targetType(type)
                .targetId(targetId)
                .sku(sku)
                .date(day)
                .title("AI 解读 · " + shortName(sku) + ("ALERT".equals(type) ? " 预警" : ""))
                .summary(text.summary())
                .riskLevel(risk)
                .alertLevel(record == null ? null : record.getLevel())
                .alertStatus(alertStatus)
                .evidence(evidence)
                .impact(text.impact())
                .actions(actions)
                .adviceDisclaimer(actions.isEmpty() ? null : ADVICE_DISCLAIMER)
                .disclaimer(DISCLAIMER)
                .generatedAt(LocalDateTime.now(SHANGHAI))
                .cached(false)
                .provider(text.provider())
                .explanationProvider(text.provider())
                .status(text.status())
                .modelError(text.error())
                .simulated(true)
                .build();
    }

    /** 图表解读：必须声明口径，禁止把筛选后的全盘数字说成单品数字。 */
    private AiDemoModels.ExplainResponse buildChartExplain(String chartKey, String sku, LocalDate day) {
        LocalDate start = "trend".equals(chartKey) ? day.minusDays(6) : day;
        MetricQuery query = sku == null ? aiDemoService.range(start, day) : aiDemoService.skuScope(start, day, sku);
        ViewModels.Overview overview = statisticsService.overview(query);
        Map<String, Object> metrics = aiDemoService.metricMap(overview);
        String chartName = switch (chartKey) {
            case "trend" -> "情感趋势";
            case "hot" -> "讨论热点";
            default -> "预警说明";
        };
        String scopeText = "trend".equals(chartKey)
                ? "这张趋势图是当前筛选下 " + start + " 至 " + day + " 的周汇总，不是单品单日数字。"
                : "这张「" + chartName + "」按统计日期 " + day + " 的当前筛选口径汇总，不是单品研判。";
        if (sku != null) {
            scopeText = scopeText.replace("单品", "「" + shortName(sku) + "」单品");
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("date", day.toString());
        facts.put("chartKey", chartKey);
        facts.put("chartName", chartName);
        facts.put("scope", sku == null ? "全盘" : sku);
        facts.put("window", start + " 至 " + day);
        facts.put("metrics", metrics);
        prevFacts(facts, start, null);

        Interpret text = interpret(facts,
                "为「" + chartName + "」图写解读：summary 先声明图表口径，再讲数字；evidence 3 条；impact 一段。",
                start, sku);

        AiDemoModels.EvidenceBlock evidence = evidenceAssembler.build("OVERVIEW", sku, start, day, metrics, List.of(),
                List.of("chart=" + chartKey + " · window=" + start + " 至 " + day));
        if (evidence != null) {
            // 图表解读同样要带证据要点，否则抽屉里「证据」段为空
            evidence.setPoints(text.evidence() == null ? List.of() : text.evidence());
        }
        if (evidence != null && nullSafe(overview.getTotalComments()) == 0) {
            return blankExplain("CHART", chartKey, sku, day, "该窗口没有可用的评论数据，暂不做解读。",
                    "NO_DATA", chartKey, null);
        }

        String baseSummary = text.summary();
        if (baseSummary == null || !baseSummary.contains("口径") && !baseSummary.contains("不是")) {
            baseSummary = scopeText + (StringUtils.hasText(baseSummary) ? " " + baseSummary : "");
        }

        return AiDemoModels.ExplainResponse.builder()
                .targetType("CHART")
                .targetId(chartKey)
                .sku(sku)
                .date(day)
                .title("AI 解读 · " + chartName)
                .summary(baseSummary)
                .riskLevel(aiDemoService.riskLevelOf(overview.getBadRate(), overview.getPsi(), null))
                .evidence(evidence)
                .impact(text.impact())
                .actions(List.of())
                .disclaimer(DISCLAIMER)
                .generatedAt(LocalDateTime.now(SHANGHAI))
                .cached(false)
                .provider(text.provider())
                .explanationProvider(text.provider())
                .status(text.status())
                .modelError(text.error())
                .simulated(true)
                .build();
    }

    private AiDemoModels.ExplainResponse blankExplain(String type, String targetId, String sku, LocalDate day,
                                                      String summary, String status, String chartKey, String error) {
        return AiDemoModels.ExplainResponse.builder()
                .targetType(type)
                .targetId(targetId)
                .sku(sku)
                .date(day)
                .title("AI 解读 · " + (sku == null ? "当前图表" : shortName(sku)))
                .summary(summary)
                .evidence(null)
                .impact("")
                .actions(List.of())
                .disclaimer(DISCLAIMER)
                .generatedAt(LocalDateTime.now(SHANGHAI))
                .cached(false)
                .provider("template")
                .explanationProvider("java")
                .status(status)
                .modelError(error)
                .simulated(true)
                .build();
    }

    // ------------------------------------------------------------------ 文本：模型 + 模板

    private record Interpret(String summary, String impact, List<String> evidence, String provider, String status,
                             String error) {
    }

    /**
     * 调解释层写文字，再用 facts 里的数字白名单逐句校验；任何一步失败都回退模板。
     * 模型不参与排序、阈值或 actionId。
     */
    private Interpret interpret(Map<String, Object> facts, String instruction, LocalDate day, String sku) {
        Set<Double> allowed = new LinkedHashSet<>();
        aiDemoService.collectNumbers(facts, allowed);
        Set<String> dateTokens = new LinkedHashSet<>();
        dateTokens.add(day.toString());
        dateTokens.add(day.minusDays(1).toString());

        AnalyzeResponse response = null;
        try {
            AnalyzeRequest request = new AnalyzeRequest();
            request.setTaskType("INSIGHT");
            request.setIntent("INSIGHT");
            request.setUtterance("生成" + day + "的舆情研判");
            request.setInstruction(instruction);
            request.setFacts(facts);
            AnalyzeRequest.Scope scope = new AnalyzeRequest.Scope();
            scope.setStartDate(day.toString());
            scope.setEndDate(day.toString());
            scope.setSku(sku);
            request.setScope(scope);
            response = platformAiFacade.analyze(request);
        } catch (Exception e) {
            log.warn("ai.insight model failed date={} sku={} reason={}", day, sku, e.toString());
        }

        if (response != null && "OK".equalsIgnoreCase(response.getStatus())
                && StringUtils.hasText(response.getConclusion())) {
            String summary = aiDemoService.scrub(response.getConclusion(), allowed, dateTokens).text();
            String impact = aiDemoService.scrub(response.getImpact(), allowed, dateTokens).text();
            if (StringUtils.hasText(summary)) {
                List<String> evidence = new ArrayList<>();
                if (response.getEvidence() != null) {
                    for (String point : response.getEvidence()) {
                        String kept = aiDemoService.scrub(point, allowed, dateTokens).text();
                        if (StringUtils.hasText(kept)) {
                            evidence.add(kept);
                        }
                    }
                }
                if (evidence.isEmpty()) {
                    evidence = templateEvidence(facts);
                }
                return new Interpret(summary, StringUtils.hasText(impact) ? impact : templateImpact(facts),
                        evidence, response.getProvider() == null ? "agentscope" : response.getProvider(), "OK", null);
            }
        }
        String status = response == null || "UNAVAILABLE".equalsIgnoreCase(response.getStatus())
                ? "MODEL_UNAVAILABLE" : "MODEL_UNAVAILABLE";
        return new Interpret(templateSummary(facts), templateImpact(facts), templateEvidence(facts),
                "template", status, response == null ? "解释层不可用" : response.getError());
    }

    /**
     * 模板结论口径：与预览一致，首句点名商品，再给 30 / 18 / 60% / -33.33 这类真实数字。
     * 模型失败时走这里，保证演示仍能讲清「先处理谁、为什么」。
     */
    @SuppressWarnings("unchecked")
    private String templateSummary(Map<String, Object> facts) {
        if (facts.containsKey("chartKey")) {
            Map<String, Object> m = asMap(facts.get("metrics"));
            return "口径：" + facts.get("window") + "，" + facts.get("scope") + "。" + chartLine(m)
                    + "这张图反映的是整体走势，不能当成某个单品的单日研判。";
        }
        String sku = String.valueOf(facts.getOrDefault("focusSku", ""));
        Map<String, Object> m = asMap(facts.get("focusMetrics"));
        boolean dispersion = Boolean.TRUE.equals(facts.get("tagDispersion"));
        List<Map<String, Object>> tags = (List<Map<String, Object>>) facts.getOrDefault("negativeTags", List.of());
        String safety = safetySentence(tags);
        StringBuilder sb = new StringBuilder();
        sb.append(facts.get("date")).append("，需要优先处理的是").append(sku).append("。")
                .append("当日 ").append(fmt(m.get("totalComments"))).append(" 条评论中有 ")
                .append(fmt(m.get("badCount"))).append(" 条差评，差评率 ")
                .append(pct(m.get("badRate"))).append("，PSI 为 ").append(numText(m.get("psi")))
                .append("，已达到差评率 40%、样本不少于 20 的预警线。");
        if (safety != null) {
            sb.append(safety);
        }
        if (dispersion) {
            sb.append("差评点分散在多个负向标签上，不宜归为单一原因。");
        }
        return sb.toString();
    }

    /** 证据段模板：只用 facts 里已有的数字，数字对不上时宁可少写。 */
    @SuppressWarnings("unchecked")
    private List<String> templateEvidence(Map<String, Object> facts) {
        List<String> points = new ArrayList<>();
        if (facts.containsKey("chartKey")) {
            Map<String, Object> m = asMap(facts.get("metrics"));
            points.add("图表口径：" + facts.get("window") + "，" + facts.get("scope") + "。");
            points.add(chartLine(m));
            points.add("图表是当前筛选的汇总，不能替代某个单品的单日研判。");
            return points;
        }
        Map<String, Object> m = asMap(facts.get("focusMetrics"));
        String sku = String.valueOf(facts.getOrDefault("focusSku", ""));
        points.add(sku + " 当日共 " + fmt(m.get("totalComments")) + " 条评论，其中差评 "
                + fmt(m.get("badCount")) + "、好评 " + fmt(m.get("goodCount")) + "、中评 "
                + fmt(m.get("midCount")) + "，差评率 " + pct(m.get("badRate")) + "。");
        points.add("PSI = (好评 − 差评) / (好评 + 差评) × 100 ≈ " + numText(m.get("psi")) + "，不含中评。");
        List<Map<String, Object>> tags = (List<Map<String, Object>>) facts.getOrDefault("negativeTags", List.of());
        if (Boolean.TRUE.equals(facts.get("tagDispersion")) && !tags.isEmpty()) {
            points.add("差评分摊在 " + tags.size() + " 个负向标签上，不宜单一归因。");
        } else if (!tags.isEmpty()) {
            points.add("主要负向标签：" + tags.get(0).get("tagName") + "。");
        }
        Object prev = facts.get("previous");
        if (prev instanceof Map<?, ?> pm && !pm.isEmpty()) {
            points.add("与前一统计日相比，评论量与差评率的变化见指标卡；持平就按持平读，不写成好转。");
        }
        return points;
    }

    private String templateImpact(Map<String, Object> facts) {
        if (facts.containsKey("chartKey")) {
            return "若当前走势继续，差评占比会进一步拉低 PSI，预警可能在同一批商品上重复触发；"
                    + "建议把这张图和单品研判对照看，不要用图表数字替代单品结论。";
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tags = (List<Map<String, Object>>) facts.getOrDefault("negativeTags", List.of());
        boolean safety = safetySentence(tags) != null;
        boolean resolved = "RESOLVED".equalsIgnoreCase(String.valueOf(asMap(facts.get("alert")).get("status")));
        StringBuilder sb = new StringBuilder();
        if (safety) {
            sb.append("使用耐受负向属于安全类，若继续出现可能扩大为批次级风险，应优先回访并核查批次。");
        } else {
            sb.append("若不处理，负向差评会继续拉低 PSI，同类问题可能扩散到更多商品。");
        }
        sb.append("同时并存的其它负向标签会持续拖累口碑，单靠客服回访无法解决。");
        if (resolved) {
            sb.append("预置规则已在该日触发；预警记录当前为已解决，但风险按差评率与 PSI 计算，"
                    + "仍需完成回访与批次核查的闭环，并用观察窗确认差评率是否回落到 40% 以下。");
        } else {
            sb.append("建议并行推进客服回访与品控批次核查，不要只做单一动作。");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 工具

    /** 样本达标优先，其余保持差评率降序；样本不足不能排第一。 */
    /** 样本达标优先：总评论 < 20 的商品不能排在第一名（演示口径，与 pickPriority 一致）。 */
    static List<AiDemoModels.SkuStat> sampleFirst(List<AiDemoModels.SkuStat> ranked) {
        List<AiDemoModels.SkuStat> ok = new ArrayList<>();
        List<AiDemoModels.SkuStat> small = new ArrayList<>();
        for (AiDemoModels.SkuStat stat : ranked) {
            if (nullSafe(stat.getTotal()) >= MIN_SAMPLE) {
                ok.add(stat);
            } else {
                small.add(stat);
            }
        }
        ok.addAll(small);
        return ok;
    }

    private Map<String, Integer> counts(List<AiDemoModels.AlertBrief> alerts) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (AiDemoModels.AlertBrief alert : alerts) {
            if (StringUtils.hasText(alert.getTargetName())) {
                out.merge(alert.getTargetName(), 1, Integer::sum);
            }
        }
        return out;
    }

    private AiDemoModels.AlertBrief alertOf(List<AiDemoModels.AlertBrief> alerts, String sku) {
        return alerts.stream()
                .filter(a -> Objects.equals(a.getTargetName(), sku))
                .max(Comparator.comparing(AiDemoModels.AlertBrief::getId))
                .orElse(null);
    }

    private String alertStatusOf(List<AiDemoModels.AlertBrief> alerts, String sku) {
        AiDemoModels.AlertBrief alert = alertOf(alerts, sku);
        return alert == null ? null : alert.getStatus();
    }

    /** 第一名原因：预警线 + 安全类标签 + 分散程度；模型可润色，但数字必须过校验。 */
    private String focusReason(AiDemoModels.SkuStat stat, ActionPlaybookService.PlaybookResult playbook,
                               List<ViewModels.FocusPoint> tags) {
        StringBuilder sb = new StringBuilder();
        if (stat.getBadRate() != null && stat.getBadRate() >= 40) {
            sb.append("已达预警线 40%。");
        }
        for (ViewModels.FocusPoint tag : tags) {
            if (tag.getTagName() != null && (tag.getTagName().contains("使用耐受"))) {
                sb.append("使用耐受（刺痛、泛红）").append(fmt(tag.getNegativeCount().doubleValue()))
                        .append(" 条须优先处理；");
                break;
            }
        }
        if (playbook.tagDispersion()) {
            sb.append("其余 ").append(Math.max(tags.size() - 1, 0)).append(" 个负向标签分散，差评点不集中。");
        } else {
            sb.append("差评集中在少数标签，可优先按主因处理。");
        }
        return sb.toString().trim();
    }

    private String plainReason(AiDemoModels.SkuStat stat) {
        return "差评率 " + pct(stat.getBadRate()) + "，PSI " + numText(stat.getPsi()) + "。";
    }

    private String safetySentence(List<Map<String, Object>> tags) {
        for (Map<String, Object> tag : tags) {
            String name = String.valueOf(tag.getOrDefault("tagName", ""));
            if (name.contains("使用耐受")) {
                return "其中使用耐受负向 " + fmt(tag.get("negativeCount")) + " 条（刺痛、泛红并已停用）属于安全类，应优先处理。";
            }
        }
        return null;
    }

    private String chartLine(Map<String, Object> m) {
        return "窗口内共 " + fmt(m.get("totalComments")) + " 条评论，差评 " + fmt(m.get("badCount"))
                + " 条，差评率 " + pct(m.get("badRate")) + "，PSI " + numText(m.get("psi")) + "。";
    }

    private void prevFacts(Map<String, Object> facts, LocalDate start, AiDemoModels.SkuStat stat) {
        LocalDate prev = start.minusDays(1);
        try {
            MetricQuery q = stat == null ? aiDemoService.range(prev, prev)
                    : aiDemoService.skuScope(prev, prev, stat.getSku());
            ViewModels.Overview o = statisticsService.overview(q);
            if (o != null && nullSafe(o.getTotalComments()) > 0) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("date", prev.toString());
                m.put("totalComments", o.getTotalComments());
                m.put("badRate", o.getBadRate());
                m.put("psi", o.getPsi());
                facts.put("prevDay", m);
            }
        } catch (Exception ignored) {
            // 前一天不在数据集区间时不输出环比，避免文案写成「上升 / 下降」误导
        }
    }

    private Map<String, Object> skuFact(AiDemoModels.InsightSku s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rank", s.getRank());
        m.put("sku", s.getSku());
        m.put("riskLevel", s.getRiskLevel());
        m.put("totalComments", s.getTotalComments());
        m.put("badCount", s.getBadCount());
        m.put("badRate", s.getBadRate());
        m.put("psi", s.getPsi());
        m.put("sampleOk", s.getSampleOk());
        return m;
    }

    /** 风险取更严的一档：全盘可能比单品好，但单品风险不能因此被稀释。 */
    private String stricter(String a, String b) {
        List<String> order = List.of("low", "medium", "high");
        int ia = a == null ? -1 : order.indexOf(a);
        int ib = b == null ? -1 : order.indexOf(b);
        int max = Math.max(ia, ib);
        return max < 0 ? null : order.get(max);
    }

    private String canonicalSku(String value) {
        Product product = AiQueryParser.requireProduct(value, productRepository.findAll());
        return product.getTitle();
    }

    private static String shortName(String sku) {
        if (sku == null) {
            return "";
        }
        return sku.replace("演示", "").replace("护肤", "");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static long nullSafe(Long v) {
        return v == null ? 0L : v;
    }

    private static String fmt(Object value) {
        if (value == null) {
            return "0";
        }
        double d = ((Number) value).doubleValue();
        return Math.abs(d - Math.rint(d)) < 1e-9 ? String.valueOf((long) d) : String.valueOf(round2(d));
    }

    private static String pct(Object value) {
        return value == null ? "无" : round2(((Number) value).doubleValue()) + "%";
    }

    private static String numText(Object value) {
        return value == null ? "无" : String.valueOf(round2(((Number) value).doubleValue()));
    }

    private static double round2(double v) {
        return Math.round(v * 100d) / 100d;
    }

    private static long nullSafe(Number v) {
        return v == null ? 0L : v.longValue();
    }
}
