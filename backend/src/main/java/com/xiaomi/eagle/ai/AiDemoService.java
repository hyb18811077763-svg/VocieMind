package com.xiaomi.eagle.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.platform.PlatformProperties;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import com.xiaomi.eagle.platform.ai.PlatformAiFacade;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.service.AlertService;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.CommentService;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * AI 洞察服务：先在调用模型前算好「今天 vs 前一日」「各 SKU 对比」「优先商品」「标签是否分散」，
 * 再让模型只写三张结论卡的标题与说明，最后校验数字。
 *
 * <p>硬约束：统计数字只来自现有服务；每次最多送 3 条评论（≤20）；模型数字对不上就丢弃该句；
 * 已解决预警必须按接口原值表述；当天结论不得混用全区间热点。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiDemoService {

    public static final String DISCLAIMER = "本页为模拟数据与 AI 生成说明，不代表真实消费者调查或功效结论。";
    public static final String QA_DISCLAIMER = "模拟数据 / AI 生成";

    private static final LocalDate Q3_DATE = LocalDate.of(2026, 11, 12);
    private static final int MAX_QUOTES = 3;
    /** 与现有预警规则一致的样本量门槛（通常 ≥ 20）。 */
    private static final long MIN_SAMPLE = 20;

    private final StatisticsService statisticsService;
    private final CommentService commentService;
    private final AlertService alertService;
    private final BeautyDemoDatasetService datasetService;
    private final CategoryRepository categoryRepository;
    private final ProductRepository productRepository;
    private final AiCacheStore cacheStore;
    private final com.xiaomi.eagle.ai.prompt.AiConfigManager configManager;
    private final ObjectMapper objectMapper;
    /** 分析端口：由 Java 算好 facts，再交给 AgentScope（失败自动 rule）写说明。 */
    private final PlatformAiFacade platformAiFacade;
    private final PlatformProperties platformProperties;
    /** 规则链路与工具链路共用的数据回显组装器，保证两条链路口径一致。 */
    private final AiEvidenceAssembler evidenceAssembler;
    /** 运营建议规则库选择器：规则回退与第 7 个工具共用，保证开关切换给出同一组 actionId。 */
    private final ActionPlaybookService actionPlaybookService;
    /** 唯一并发门控与降级协调器：所有模型入口共用一次预算。 */
    private final AiRunCoordinator runCoordinator;
    /** 路由链路：模型/规则产出任务单，再交给分析 Agent。开关默认关闭。 */
    private final com.xiaomi.eagle.ai.routing.RoutingService routingService;
    private final com.xiaomi.eagle.ai.routing.RouteCoverageChecker coverageChecker;
    /** 本机配置：只用于读 routing.enabled，不参与远端热更新字段。 */
    private final AiProperties aiProperties;

    // ------------------------------------------------------------------ 分析端口（AgentScope）

    /** 统一走分析端口；保留方法名是为了不改动其他调用点。 */
    private boolean viaPort() {
        // Python 已退役：报告说明统一走 PlatformAiFacade，模型不可用时由 rule 兜底。
        return true;
    }

    /**
     * 解释侧结果：headline + points 继续喂报告三张卡（旧展示路径），
     * conclusion / evidence / causes / actions 是四段结构，给新版助手面板用。
     */
    private record Narrative(String headline, List<String> points, String text, String status,
                             String error, String provider, boolean corrected,
                             String conclusion, String riskLevel, List<String> evidencePoints,
                             List<String> causes, String impact,
                             List<AiDemoModels.AnswerAction> actions) {
    }

    /**
     * 调分析端口（JVM 内 AgentScope，失败自动 rule）。facts 由 Java 算好，模型只写说明；
     * 返回文本仍要过与模型同一套数字白名单，fact 之外的数字直接丢弃。
     */
    private Narrative narrate(String taskType, AiIntentResolver.Intent intent, String utterance,
                              String questionId, String sku, LocalDate start, LocalDate end,
                              Map<String, Object> facts) {
        return narrate(taskType, intent, utterance, questionId, sku, start, end, facts, null);
    }

    /**
     * 带上下文的解释：context 会一路传到 Facade/SDK，让多张卡片共享同一截止时间与模型计数。
     */
    private Narrative narrate(String taskType, AiIntentResolver.Intent intent, String utterance,
                              String questionId, String sku, LocalDate start, LocalDate end,
                              Map<String, Object> facts, AiRunContext context) {
        AnalyzeRequest request = new AnalyzeRequest();
        request.setTaskType(taskType);
        request.setIntent(intent == null ? null : intent.name());
        request.setUtterance(utterance);
        AnalyzeRequest.Scope scope = new AnalyzeRequest.Scope();
        scope.setStartDate(start == null ? null : start.toString());
        scope.setEndDate(end == null ? null : end.toString());
        scope.setSku(sku);
        scope.setQuestionId(questionId);
        request.setScope(scope);
        request.setFacts(facts);
        request.setInstruction("只解释 facts 里的数字，不要重算，不要写成真实消费者调查");

        AnalyzeResponse response;
        try {
            response = platformAiFacade.analyze(request, context);
        } catch (RuntimeException e) {
            log.warn("ai.port error={}", e.getMessage());
            return new Narrative(null, List.of(), "", "MODEL_UNAVAILABLE", e.getMessage(), "agentscope", false,
                    null, null, List.of(), List.of(), null, List.of());
        }
        if (response == null) {
            return new Narrative(null, List.of(), "", "MODEL_UNAVAILABLE", "AI 服务无响应", "agentscope", false,
                    null, null, List.of(), List.of(), null, List.of());
        }
        String status = response.getStatus() == null ? "UNAVAILABLE" : response.getStatus().toUpperCase(Locale.ROOT);
        if (!"OK".equals(status)) {
            String error = "agentscope: " + status
                    + (StringUtils.hasText(response.getError()) ? " " + response.getError() : "");
            log.warn("ai.port status={} error={}", status, response.getError());
            return new Narrative(null, List.of(), "", "MODEL_UNAVAILABLE", error, response.getProvider() == null ? "agentscope" : response.getProvider(), false,
                    null, null, List.of(), List.of(), null, List.of());
        }

        Set<Double> allowed = new LinkedHashSet<>();
        collectNumbers(facts, allowed);
        Set<String> dateTokens = new LinkedHashSet<>();
        collectDates(facts, dateTokens);

        boolean corrected = false;
        List<String> points = new ArrayList<>();
        for (String point : response.getPoints() == null ? List.<String>of() : response.getPoints()) {
            if (!StringUtils.hasText(point)) {
                continue;
            }
            Scrubbed scrubbed = scrub(point, allowed, dateTokens);
            corrected = corrected || scrubbed.corrected;
            if (StringUtils.hasText(scrubbed.text)) {
                points.add(scrubbed.text);
            }
        }
        // 结论优先取 conclusion；只给了 headline 的旧响应也能落到四段第一段
        String rawConclusion = StringUtils.hasText(response.getConclusion())
                ? response.getConclusion() : response.getHeadline();
        Scrubbed head = scrub(rawConclusion == null ? "" : rawConclusion, allowed, dateTokens);
        corrected = corrected || head.corrected;
        if (points.isEmpty() && !StringUtils.hasText(head.text)) {
            return new Narrative(null, List.of(), "", "MODEL_UNAVAILABLE", "模型返回空内容", "agentscope", corrected,
                    null, null, List.of(), List.of(), null, List.of());
        }
        List<String> evidence = scrubList(response.getEvidence(), allowed, dateTokens);
        List<String> causes = scrubList(response.getCauses(), allowed, dateTokens);
        // 影响段：模型给 impact 就用 impact；只给旧 causes 时把原因并进影响，避免第四段空白
        String impactRaw = StringUtils.hasText(response.getImpact())
                ? response.getImpact() : String.join("", causes);
        Scrubbed impactScrub = scrub(impactRaw, allowed, dateTokens);
        corrected = corrected || impactScrub.corrected;
        List<AiDemoModels.AnswerAction> actions = new ArrayList<>();
        for (com.xiaomi.eagle.platform.ai.AnswerActionDto dto
                : response.getActions() == null ? List.<com.xiaomi.eagle.platform.ai.AnswerActionDto>of() : response.getActions()) {
            if (dto == null || !StringUtils.hasText(dto.getText())) {
                continue;
            }
            Scrubbed scrubbed = scrub(dto.getText(), allowed, dateTokens);
            corrected = corrected || scrubbed.corrected;
            if (!StringUtils.hasText(scrubbed.text)) {
                continue;
            }
            actions.add(fromDto(dto, scrubbed.text));
        }
        // 模型仍输出旧的 headline + points 时，把 points 当作依据降级映射，四段不至于空白
        if (evidence.isEmpty()) {
            evidence = new ArrayList<>(points);
        }
        List<String> pointsCompat = points.isEmpty() ? evidence : points;
        // 证据句之间必须有分隔：模型偶尔不写句末标点，直接拼会出现「-33.33其余 5 个商品…」这种粘连
        String text = pointsCompat.isEmpty() ? head.text : humanize(String.join(" ", pointsCompat));
        return new Narrative(head.text, pointsCompat, text, "OK", null, response.getProvider() == null ? "agentscope" : response.getProvider(), corrected,
                head.text, normalizeRisk(response.getRiskLevel()), evidence, causes, impactScrub.text(), actions);
    }

    /**
     * 模型偶尔把 facts 的字段名原样写进句子（如「dayTags 显示…」「negativeCount 为 33」）。
     * 这些是内部字段名，展示前统一换成中文，避免把接口结构漏给用户；不涉及任何数字。
     */
    /**
     * 模型把 facts 字段名当文案的标记：小写字母开头的英文标识（dayTags / matchedTotal / negativeTags…）。
     * 中文说明里不该出现这类 token，出现即说明它在复述接口结构，不是写给用户看的。
     */
    private static final java.util.regex.Pattern FIELD_DUMP = java.util.regex.Pattern.compile("[a-z][a-zA-Z]{2,}");

    /** 含内部字段名的句子整句丢掉，保留同一回答里干净的句子；全丢光才退回原句。 */
    private String dropLeakySentences(String text) {
        if (!looksLikeFieldDump(text)) {
            return text;
        }
        // 整段（到下一个句末标点为止）删除含字段名的分句，避免只删掉几个字留下残句
        String out = text.replaceAll("[^。；！？]*?" + FIELD_DUMP.pattern() + "[^。；！？]*[。；！？]?", "")
                .replaceAll("^[，、；：\\s]+", "")
                .trim();
        return StringUtils.hasText(out) ? out : text;
    }

    private boolean looksLikeFieldDump(String text) {
        if (!StringUtils.hasText(text)) {
            return false;
        }
        return FIELD_DUMP.matcher(text).find();
    }

    private String humanize(String text) {
        if (!StringUtils.hasText(text)) {
            return text;
        }
        return text
                .replace("dayTags", "负向标签")
                .replace("negativeCount", "负向条数")
                .replace("negativeRatio", "负向占比")
                .replace("tagDispersion", "差评点分散")
                .replace("sampleOk", "样本达标")
                .replace("otherSkuSummary", "其余商品")
                .replace("priorityTotalComments", "商品评论量")
                .replace("badRate", "差评率")
                // 去掉被过滤后留下的空括号与多余空格，避免「差评点分散（）」「， 其余」
                .replace("（）", "")
                .replace("()", "")
                .replace("负向标签 显示", "负向标签显示")
                .replace("、，", "，")
                .replace("，、", "，")
                .replace("，，", "，")
                .replace("；，", "；")
                .replaceAll("([，；。、])\\s+", "$1")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    /** 列表字段统一过一遍数字白名单；被过滤掉的句子直接丢，宁缺不错。 */
    private List<String> scrubList(List<String> values, Set<Double> allowed, Set<String> dateTokens) {
        List<String> kept = new ArrayList<>();
        if (values == null) {
            return kept;
        }
        for (String value : values) {
            if (!StringUtils.hasText(value)) {
                continue;
            }
            Scrubbed scrubbed = scrub(value, allowed, dateTokens);
            if (StringUtils.hasText(scrubbed.text)) {
                kept.add(scrubbed.text);
            }
        }
        return kept;
    }

    /** riskLevel 只允许三个枚举；模型给了别的值时返回 null，由 Java 按 §5.4 回填。 */
    private String normalizeRisk(String risk) {
        if (!StringUtils.hasText(risk)) {
            return null;
        }
        String value = risk.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "high", "medium", "mid", "low" -> "mid".equals(value) ? "medium" : value;
            default -> null;
        };
    }

    /**
     * 动作优先级：规则库用 P0 / P1 / P2，旧模板与旧模型用 high / medium / low。
     *
     * <p>为什么不能继续复用 normalizeRisk：那个方法只认三档风险，会把安全类动作的 P0
     * 改成「中」，界面上就看不出「触发即 P0」了。这里把旧值映射到新枚举，未知值按 P1。
     */
    private String normalizePriority(String priority) {
        if (!StringUtils.hasText(priority)) {
            return "P1";
        }
        return switch (priority.trim().toUpperCase(Locale.ROOT)) {
            case "P0", "HIGH" -> "P0";
            case "P2", "LOW" -> "P2";
            default -> "P1";
        };
    }

    /** 品类名转现有 categoryId；查不到就不加过滤，保持「按接口原值」口径。 */
    void applyCategory(MetricQuery query, String categoryName) {
        if (!StringUtils.hasText(categoryName)) {
            return;
        }
        Long categoryId = resolveCategory(categoryName);
        if (categoryId != null) {
            query.setCategoryId(categoryId);
        }
    }

    private LocalDate parseOrNull(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 报告 / 简报

    /** 只读缓存：GET 不生成、不 scan、不打模型；没有缓存返回 null。 */
    public AiDemoModels.ReportResponse getReport(String type, LocalDate date) {
        ViewModels.DatasetView dataset = currentDataset(null);
        LocalDate day = resolveDay(dataset, date);
        String kind = resolveKind(type);
        return cacheStore.readReport(kind, day).orElse(null);
    }

    /** 包内可见：AI 分析师（今日研判 / 解读）复用同一套默认日期与区间校验。 */
    LocalDate resolveDay(ViewModels.DatasetView dataset, LocalDate date) {
        LocalDate day = date != null ? date : dataset.getDefaultScanDate();
        if (day == null) {
            throw new BusinessException("数据集没有可用的默认日期，请显式传入 date");
        }
        requireInDataset(dataset, day, "日期");
        return day;
    }

    private String resolveKind(String type) {
        String kind = StringUtils.hasText(type) ? type.trim().toUpperCase(Locale.ROOT) : "DAILY";
        if (!"DAILY".equals(kind) && !"WEEKLY".equals(kind)) {
            throw new BusinessException("type 只能是 DAILY 或 WEEKLY");
        }
        return kind;
    }

    /** 首页一行入口的结论：只用接口数字拼接，和缓存里的内容保持一致。 */
    String headline(DailyBundle b, String kind) {
        if (b.priority == null) {
            return "本期未识别出优先商品";
        }
        String when = "DAILY".equals(kind) ? "当日" : "本期";
        String summary = otherSkuSummary(b);
        return "优先跟进" + b.priority.getSku() + " · " + when + "差评率 " + pct(b.priority.getBadRate())
                + (StringUtils.hasText(summary) ? "，" + summary : "");
    }

    /** 首页轮播的三条短要点：全部由接口事实拼接，不写死数字，也不让模型报数。 */
    List<String> headlines(DailyBundle b, String kind) {
        List<String> out = new ArrayList<>();
        out.add(headline(b, kind));
        boolean daily = "DAILY".equals(kind);

        if (b.previous != null && b.today.getBadRate() != null && b.previous.getBadRate() != null) {
            double diff = b.today.getBadRate() - b.previous.getBadRate();
            String when = daily ? "较前一日" : "较上一周期";
            if (Math.abs(diff) < 0.005) {
                out.add(when + "差评率基本持平，仍为 " + pct(b.today.getBadRate()));
            } else {
                out.add(when + (diff > 0 ? "上升 " : "下降 ")
                        + String.format(Locale.ROOT, "%.2f 个百分点，现为 ", Math.abs(diff))
                        + pct(b.today.getBadRate()));
            }
        } else {
            out.add("查看完整简报，了解与上一周期的对比");
        }

        ViewModels.FocusPoint top = b.negativeTags == null ? null : b.negativeTags.stream()
                .max((x, y) -> Long.compare(nullSafe(x.getNegativeCount()), nullSafe(y.getNegativeCount())))
                .orElse(null);
        if (top != null) {
            StringBuilder line = new StringBuilder("主要槽点是「").append(top.getTagName()).append("」");
            if (nullSafe(top.getNegativeCount()) > 0) {
                line.append("，涉及 ").append(top.getNegativeCount()).append(" 条差评");
            }
            if (b.dispersion) {
                line.append("；差评点较分散，共 ").append(b.negativeTags.size()).append(" 个负向标签");
            }
            out.add(line.toString());
        } else {
            out.add("查看完整简报，查看本期主要差评点");
        }
        return out;
    }

    private String pct(Double value) {
        if (value == null) {
            return "—";
        }
        return String.format(Locale.ROOT, "%.2f%%", value);
    }

    // ------------------------------------------------------------------ 问答

    public AiDemoModels.QaResponse ask(String questionId) {
        return ask(questionId, null, false);
    }

    /** 生成入口：refresh=false 且缓存命中时直接返回缓存，不打模型。 */
    public AiDemoModels.QaResponse ask(String questionId, LocalDate date, boolean refresh) {
        String id = resolveQuestionId(questionId);
        ViewModels.DatasetView dataset = currentDataset(null);
        LocalDate scanDay = resolveQaDay(dataset, date);
        if (!"Q3".equals(id)) {
            requireInDataset(dataset, scanDay, "日期");
        }
        LocalDate cacheDate = "Q3".equals(id) ? Q3_DATE : scanDay;
        com.xiaomi.eagle.ai.AiGenerationVersion version =
                cacheStore.currentVersion(configManager.current());
        if (!refresh) {
            AiDemoModels.QaResponse cached = cacheStore.readQaReusable(id, cacheDate, version).orElse(null);
            if (cached != null) {
                log.info("ai.qa.cache hit question={} date={} status={}", id, cacheDate, cached.getStatus());
                return cached;
            }
        }
        AiDemoModels.QaResponse fresh = buildAnswer(dataset, id, scanDay);
        cacheStore.saveQa(id, cacheDate, fresh, version);
        return fresh;
    }

    /** 只读缓存：GET 不生成、不 scan、不打模型；没有缓存返回 null。 */
    public AiDemoModels.QaResponse getQa(String questionId, LocalDate date) {
        String id = resolveQuestionId(questionId);
        ViewModels.DatasetView dataset = currentDataset(null);
        LocalDate scanDay = resolveQaDay(dataset, date);
        if (!"Q3".equals(id)) {
            requireInDataset(dataset, scanDay, "日期");
        }
        LocalDate cacheDate = "Q3".equals(id) ? Q3_DATE : scanDay;
        return cacheStore.readQa(id, cacheDate).orElse(null);
    }

    private String resolveQuestionId(String questionId) {
        String id = StringUtils.hasText(questionId) ? questionId.trim().toUpperCase(Locale.ROOT) : "";
        if (!"Q1".equals(id) && !"Q2".equals(id) && !"Q3".equals(id) && !"Q4".equals(id)) {
            throw new BusinessException("questionId 只能是 Q1 / Q2 / Q3 / Q4");
        }
        return id;
    }

    private LocalDate resolveQaDay(ViewModels.DatasetView dataset, LocalDate date) {
        LocalDate day = date != null ? date : (dataset.getDefaultScanDate() != null
                ? dataset.getDefaultScanDate() : dataset.getDefaultEndDate());
        if (day == null) {
            throw new BusinessException("数据集没有可用的默认日期，请显式传入 date");
        }
        return day;
    }

    private AiDemoModels.QaResponse buildAnswer(ViewModels.DatasetView dataset, String id, LocalDate scanDay) {
        long started = System.currentTimeMillis();
        LocalDate defaultStart = dataset.getDefaultStartDate() != null
                ? dataset.getDefaultStartDate() : dataset.getStartDate();
        LocalDate defaultEnd = dataset.getDefaultEndDate() != null
                ? dataset.getDefaultEndDate() : dataset.getEndDate();

        Map<String, Object> facts = new LinkedHashMap<>();
        Map<String, Object> metricMap = new LinkedHashMap<>();
        List<AiDemoModels.Quote> quotes = new ArrayList<>();
        List<AiDemoModels.Source> sources = new ArrayList<>();
        String question;
        String status = "OK";
        String modelError = null;
        Long productId = null;
        String skuName = null;
        String windowStart;
        String windowEnd;
        String alertStatus = null;
        Boolean tagDispersion = null;

        switch (id) {
            case "Q1" -> {
                question = "哪个商品最该优先处理";
                windowStart = scanDay.toString();
                windowEnd = scanDay.toString();
                LocalDate prev = scanDay.minusDays(1);
                LocalDate prevArg = prev.isBefore(dataset.getStartDate()) ? null : prev;
                DailyBundle b = buildFacts(scanDay, scanDay, prevArg, prevArg);
                metricMap.put("totalComments", b.today.getTotalComments());
                metricMap.put("badCount", b.today.getBadCount());
                metricMap.put("badRate", b.today.getBadRate());
                metricMap.put("psi", b.today.getPsi());
                metricMap.put("alertCount", (long) b.alerts.size());
                if (b.priority != null) {
                    metricMap.put("priorityTotalComments", b.priority.getTotal());
                    metricMap.put("priorityBadCount", b.priority.getBadCount());
                    metricMap.put("priorityBadRate", b.priority.getBadRate());
                    metricMap.put("priorityPsi", b.priority.getPsi());
                    productId = b.priority.getProductId();
                    skuName = b.priority.getSku();
                }
                AiDemoModels.AlertBrief alert = alertFor(b.alerts, skuName);
                if (alert != null) {
                    metricMap.put("threshold", alert.getThreshold());
                    alertStatus = alert.getStatus();
                }
                quotes = b.quotes;
                tagDispersion = b.dispersion;
                facts.putAll(b.facts);
                facts.put("scope", "商品优先级判断");
                facts.put("note", "回答要说明为什么单看全盘平均数会掩盖单品，并给出优先商品与其余商品差评率对照");
                sources.add(source("GET /api/dashboard/overview", queryMap(scanDay, scanDay)));
                if (prevArg != null) {
                    sources.add(source("GET /api/dashboard/overview", queryMap(prevArg, prevArg)));
                }
                sources.add(source("GET /api/dashboard/ranking", queryMap(scanDay, scanDay, "dimension", "sku")));
                sources.add(source("GET /api/alerts/records", queryMap(null, null, "page", 1, "size", 100,
                        "windowStart", scanDay.toString(), "windowEnd", scanDay.toString())));
                if (skuName != null) {
                    sources.add(source("GET /api/analysis/focus-points",
                            queryMap(scanDay, scanDay, "sku", skuName, "limit", 60)));
                    sources.add(source("GET /api/search/comments",
                            queryMap(scanDay, scanDay, "sku", skuName, "sentiment", -1, "size", 20)));
                }
            }
            case "Q2" -> {
                question = "保湿差评在抱怨什么";
                String keyword = "保湿";
                MetricQuery q = range(scanDay, scanDay);
                q.setSentiment(-1);
                ViewModels.SearchResult result = commentService.search(keyword, q, 1, 20);
                boolean expanded = false;
                if (result.getTotal() < 5) {
                    q = range(defaultStart, defaultEnd);
                    q.setSentiment(-1);
                    result = commentService.search(keyword, q, 1, 20);
                    expanded = true;
                }
                windowStart = q.getStartDate().toString();
                windowEnd = q.getEndDate().toString();
                MetricQuery tagQuery = range(q.getStartDate(), q.getEndDate());
                tagQuery.setKeyword(keyword);
                List<ViewModels.FocusPoint> tags = negativeTags(tagQuery, 60);
                boolean dispersion = isDispersion(tags, result.getTotal() == null ? 0 : result.getTotal());

                metricMap.put("total", result.getTotal());
                metricMap.put("badCount", result.getBadCount());
                metricMap.put("negativeTagCount", (long) tags.size());
                metricMap.put("rangeDays", ChronoUnit.DAYS.between(q.getStartDate(), q.getEndDate()) + 1);
                quotes = pickQuotes(result.getRecords());
                tagDispersion = dispersion;

                facts.put("scope", "关键词：保湿（差评）");
                facts.put("keyword", keyword);
                facts.put("windowStart", windowStart);
                facts.put("windowEnd", windowEnd);
                facts.put("expandedToDefaultRange", expanded);
                facts.put("matchedTotal", result.getTotal());
                facts.put("metrics", new LinkedHashMap<>(metricMap));
                facts.put("negativeTags", focusFacts(tags));
                facts.put("tagDispersion", dispersion);
                facts.put("quotes", quoteFacts(quotes));
                facts.put("quoteCount", quotes.size());
                facts.put("note", "只回答保湿相关差评在抱怨什么；条数只能引用 matchedTotal；不得写成真实消费者调查");
                sources.add(source("GET /api/search/comments",
                        queryMap(q.getStartDate(), q.getEndDate(), "keyword", keyword, "sentiment", -1,
                                "page", 1, "size", 20)));
                sources.add(source("GET /api/analysis/focus-points",
                        queryMap(q.getStartDate(), q.getEndDate(), "keyword", keyword, "limit", 60)));
            }
            case "Q4" -> {
                question = "口红差评主要在抱怨什么";
                String keyword = "口红";
                MetricQuery q = range(scanDay, scanDay);
                q.setSentiment(-1);
                ViewModels.SearchResult result = commentService.search(keyword, q, 1, 20);
                boolean expanded = false;
                if (result.getTotal() < 5) {
                    q = range(defaultStart, defaultEnd);
                    q.setSentiment(-1);
                    result = commentService.search(keyword, q, 1, 20);
                    expanded = true;
                }
                windowStart = q.getStartDate().toString();
                windowEnd = q.getEndDate().toString();
                MetricQuery tagQuery = range(q.getStartDate(), q.getEndDate());
                tagQuery.setKeyword(keyword);
                List<ViewModels.FocusPoint> tags = negativeTags(tagQuery, 60);
                boolean dispersion = isDispersion(tags, result.getTotal() == null ? 0 : result.getTotal());

                metricMap.put("total", result.getTotal());
                metricMap.put("badCount", result.getBadCount());
                metricMap.put("negativeTagCount", (long) tags.size());
                metricMap.put("rangeDays", ChronoUnit.DAYS.between(q.getStartDate(), q.getEndDate()) + 1);
                quotes = pickQuotes(result.getRecords());
                tagDispersion = dispersion;

                facts.put("scope", "关键词：口红（差评）");
                facts.put("keyword", keyword);
                facts.put("windowStart", windowStart);
                facts.put("windowEnd", windowEnd);
                facts.put("expandedToDefaultRange", expanded);
                facts.put("matchedTotal", result.getTotal());
                facts.put("metrics", new LinkedHashMap<>(metricMap));
                facts.put("negativeTags", focusFacts(tags));
                facts.put("tagDispersion", dispersion);
                facts.put("quotes", quoteFacts(quotes));
                facts.put("quoteCount", quotes.size());
                facts.put("note", "只回答口红相关差评在抱怨什么；条数只能引用 matchedTotal；"
                        + "差评点分散时不得归结为单一槽点；不得写成真实消费者调查或功效结论");
                sources.add(source("GET /api/search/comments",
                        queryMap(q.getStartDate(), q.getEndDate(), "keyword", keyword, "sentiment", -1,
                                "page", 1, "size", 20)));
                sources.add(source("GET /api/analysis/focus-points",
                        queryMap(q.getStartDate(), q.getEndDate(), "keyword", keyword, "limit", 60)));
            }
            case "Q3" -> {
                question = "11-12 预警该怎么跟";
                windowStart = Q3_DATE.toString();
                windowEnd = Q3_DATE.toString();
                if (dataset.getStartDate() != null && Q3_DATE.isBefore(dataset.getStartDate())
                        || dataset.getEndDate() != null && Q3_DATE.isAfter(dataset.getEndDate())) {
                    status = "NO_DATA";
                    metricMap.put("alertCount", 0);
                    facts.put("date", Q3_DATE.toString());
                    facts.put("note", "该日期不在数据集区间内，不能编造预警");
                } else {
                    List<AiDemoModels.AlertBrief> alerts = alertsCovering(Q3_DATE, Q3_DATE);
                    boolean scanned = false;
                    if (alerts.isEmpty()) {
                        try {
                            alertService.scan(Q3_DATE);
                            scanned = true;
                        } catch (BusinessException e) {
                            log.warn("ai.qa.scan rejected date={} message={}", Q3_DATE, e.getMessage());
                        }
                        alerts = alertsCovering(Q3_DATE, Q3_DATE);
                    }
                    metricMap.put("alertCount", (long) alerts.size());
                    AiDemoModels.AlertBrief alert = alerts.isEmpty() ? null : alerts.get(0);
                    if (alert != null) {
                        metricMap.put("metricValue", alert.getMetricValue());
                        metricMap.put("threshold", alert.getThreshold());
                        alertStatus = alert.getStatus();
                        skuName = alert.getTargetName();
                        MetricQuery q = range(Q3_DATE, Q3_DATE);
                        if (StringUtils.hasText(alert.getTargetName())) {
                            q.setSku(alert.getTargetName());
                        }
                        List<ViewModels.FocusPoint> tags = negativeTags(q, 60);
                        ViewModels.Overview daySku = statisticsService.overview(q);
                        tagDispersion = isDispersion(tags, daySku == null ? 0L : nullSafe(daySku.getBadCount()));
                        quotes = quotes(q);
                        productId = productIdOf(alert.getTargetName());
                        sources.add(source("GET /api/search/comments",
                                queryMap(Q3_DATE, Q3_DATE, "sku", alert.getTargetName(), "sentiment", -1)));
                        sources.add(source("GET /api/analysis/focus-points",
                                queryMap(Q3_DATE, Q3_DATE, "sku", alert.getTargetName(), "limit", 60)));
                    }
                    facts.put("date", Q3_DATE.toString());
                    facts.put("alerts", alertFacts(alerts));
                    facts.put("alertCount", alerts.size());
                    facts.put("quotes", quoteFacts(quotes));
                    facts.put("quoteCount", quotes.size());
                    facts.put("note", "状态必须用接口原值；RESOLVED 要写「当前为已解决」，并说明接下来核对原话即可，不要当成待办预警");
                    sources.add(source("GET /api/alerts/records",
                            queryMap(null, null, "page", 1, "size", 100, "windowStart", Q3_DATE.toString(),
                                    "windowEnd", Q3_DATE.toString())));
                    if (scanned) {
                        sources.add(source("POST /api/alerts/scan", Map.of("scanDate", Q3_DATE.toString())));
                    }
                }
            }
            default -> throw new BusinessException("questionId 只能是 Q1 / Q2 / Q3 / Q4");
        }

        if (metricMap.isEmpty() && "OK".equals(status)) {
            status = "NO_DATA";
        }

        String answerText = "";
        boolean corrected = false;
        if ("OK".equals(status)) {
            Narrative portNarrative = narrate("QA", AiIntentResolver.forQuestion(id), question, id, skuName,
                    parseOrNull(windowStart), parseOrNull(windowEnd), facts);
            if (portNarrative != null) {
                if ("OK".equals(portNarrative.status())) {
                    answerText = portNarrative.text();
                    corrected = portNarrative.corrected();
                } else {
                    status = "MODEL_UNAVAILABLE";
                    modelError = portNarrative.error();
                }
            }
        }

        // 两条链路（端口 / 直连模型）都可能在说明里回显 facts 字段名，出口统一清洗一次
        String cleaned = dropLeakySentences(answerText);
        if (!cleaned.equals(answerText)) {
            corrected = true;
        }
        answerText = humanize(cleaned);

        log.info("ai.qa question={} status={} corrected={} elapsedMs={}",
                id, status, corrected, System.currentTimeMillis() - started);

        return AiDemoModels.QaResponse.builder()
                .questionId(id)
                .question(question)
                .metrics(metricMap)
                .answerText(answerText)
                .quotes(quotes)
                .sources(sources)
                .corrected(corrected)
                .status(status)
                .modelError(modelError)
                .disclaimer(QA_DISCLAIMER)
                .productId(productId)
                .skuName(skuName)
                .windowStart(windowStart)
                .windowEnd(windowEnd)
                .alertStatus(alertStatus)
                .tagDispersion(tagDispersion)
                .cached(false)
                .generatedAt(LocalDateTime.now())
                .build();
    }

    // ------------------------------------------------------------------ 自然语言入口

    /**
     * 自然语言入口。两条链路，前端合同不变（始终只调 POST /api/ai/nl/ask）：
     *
     * <ol>
     *   <li>agent：模型先决定调哪个只读工具，Java 只按要求取数（开关打开且 provider=agentscope）；</li>
     *   <li>rule：沿用原规则意图 + 现有取数 + /v1/analyze 解释，作为兜底。</li>
     * </ol>
     *
     * <p>为什么保留规则链路：模型未开、超时、Python 挂了、数字校验不过时演示不能挂；
     * 但兜底也不能再抛「目前只支持…」的 400，要带 3 条引导让用户继续问。
     */
    public AiDemoModels.NlResponse nlAsk(String text, LocalDate date) {
        return nlAsk(text, date, null);
    }

    /**
     * 追问入口：context 只用于补商品 / 日期与展示引用条，绝不把历史消息传给模型。
     * 每轮仍然是「本轮 text + 本轮 facts」，服务端也不会按 refId 续写多轮对话。
     */
    public AiDemoModels.NlResponse nlAsk(String text, LocalDate date, AiDemoModels.AskContext context) {
        return nlAsk(text, date, context, null);
    }

    /**
     * 带会话历史的追问：history 只是上一轮的结论摘要，工具数据一律本轮重新取，
     * 避免用昨天的事实回答今天的问题。
     */
    public AiDemoModels.NlResponse nlAsk(String text, LocalDate date, AiDemoModels.AskContext context,
                                         String history) {
        if (!StringUtils.hasText(text)) {
            throw new BusinessException("text 不能为空");
        }
        // 兼容入口只负责建上下文；真正执行走五参数重载，避免同一请求重复购买名额。
        AiRunContext runContext = runCoordinator.newContext("nl-" + System.nanoTime(), "system", null,
                System.currentTimeMillis(), null);
        return nlAsk(text, date, context, history, runContext);
    }

    /**
     * 单次执行入口：调用方（controller/会话服务）已经建好上下文时只执行一次，
     * 不再新建上下文，也不再重复获取并发名额。
     */
    public AiDemoModels.NlResponse nlAsk(String text, LocalDate date, AiDemoModels.AskContext context,
                                         String history, AiRunContext runContext) {
        return nlAsk(text, date, context, history, runContext, null);
    }

    /**
     * 带待澄清计划入口：pending 来自同一会话最近一次追问（TTL 15 分钟内），
     * 只用于补齐商品/时间，合并后仍要重新过完整校验，不直接继承旧预算。
     */
    public AiDemoModels.NlResponse nlAsk(String text, LocalDate date, AiDemoModels.AskContext context,
                                         String history, AiRunContext runContext,
                                         com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute pending) {
        if (!StringUtils.hasText(text)) {
            throw new BusinessException("text 不能为空");
        }
        ViewModels.DatasetView dataset = currentDataset(context);
        // ① 页面范围超过已有数据时，先解释覆盖区间；不静默缩短窗口，也不先跑模型再抛日期异常。
        if (context != null && context.getFrom() != null && context.getTo() != null
                && ((dataset.getStartDate() != null && context.getFrom().isBefore(dataset.getStartDate()))
                    || (dataset.getEndDate() != null && context.getTo().isAfter(dataset.getEndDate())))) {
            String message = "当前可分析日期为 " + dataset.getStartDate() + " 至 " + dataset.getEndDate()
                    + "。你选择的 " + context.getFrom() + " 至 " + context.getTo()
                    + " 超出已有数据范围，请在日期筛选中调整后重新提问；当前无法给出所选完整区间的分析。";
            return AiDemoModels.NlResponse.builder().question(text).utterance(text)
                    .status("NEEDS_CLARIFICATION").intent("DATE_COVERAGE")
                    .headline(message).conclusion(message).answerText(message).metrics(Map.of())
                    .points(List.of()).actions(List.of()).sources(List.of()).quotes(List.of())
                    .provider("rule").explanationProvider("java").generatedAt(LocalDateTime.now()).build();
        }
        LocalDate effectiveDate = date != null ? date
                : (context == null ? null : context.getDate());
        LocalDate day = resolveQaDay(dataset, effectiveDate);
        requireInDataset(dataset, day, "日期");
        String question = text.trim();
        AiRunContext ctx = runContext != null ? runContext
                : runCoordinator.newContext("nl-" + System.nanoTime(), "system", null,
                System.currentTimeMillis(), null);

        // 路由开关默认关闭：关闭时下面这段分支完全不进，原问答行为与历史版本一致。
        // 路由链路需要模型：provider=rule / 无 key 时不创建 RouterAgent，也不进入这条路，
        // 继续走原有规则问答（0 次模型调用），避免"路由成功但没人能分析"的假成功。
        if (aiProperties.getRouting().isEnabled() && platformAiFacade.agentEnabled(ctx)) {
            return routedAsk(question, dataset, day, context, history, ctx, pending);
        }
        if (!platformAiFacade.agentEnabled(ctx)) {
            // 模型未开启：纯规则回答，不占模型预算，也不静默调用 narrate。
            return ruleAsk(question, dataset, day, context, false);
        }
        long started = System.currentTimeMillis();
        return runCoordinator.execute(ctx,
                c -> agentAsk(question, dataset, day, history, c),
                c -> ruleAsk(question, dataset, day, context, false));
    }

    /** 纯规则入口：不调用 Agent、不调用 narrate/Facade，供降级与离线评测使用。 */
    public AiDemoModels.NlResponse nlAskRuleOnly(String text, LocalDate date, AiDemoModels.AskContext context) {
        if (!StringUtils.hasText(text)) {
            throw new BusinessException("text 不能为空");
        }
        ViewModels.DatasetView dataset = currentDataset(context);
        LocalDate effectiveDate = date != null ? date : (context == null ? null : context.getDate());
        LocalDate day = resolveQaDay(dataset, effectiveDate);
        requireInDataset(dataset, day, "日期");
        return ruleAsk(text.trim(), dataset, day, context, false);
    }

    /** 规则链路：原 nlAsk 的实现，识别不了意图时返回 UNSUPPORTED + 引导，而不是 400。 */
    private AiDemoModels.NlResponse ruleAsk(String text, ViewModels.DatasetView dataset, LocalDate day,
                                           AiDemoModels.AskContext context) {
        return ruleAsk(text, dataset, day, context, true);
    }

    /**
     * 规则取数与模板组装。allowModel=false 时只输出 Java 模板，绝不请求模型，
     * 用于「模型已失败」的兜底，保证一次 HTTP 只发生一轮付费调用。
     */
    private AiDemoModels.NlResponse ruleAsk(String text, ViewModels.DatasetView dataset, LocalDate day,
                                           AiDemoModels.AskContext context, boolean allowModel) {
        AiIntentResolver.Resolution resolution;
        try {
            resolution = resolveWithContext(text, dataset, day, context);
        } catch (BusinessException e) {
            if (e.getMessage() != null && e.getMessage().startsWith(AiQueryParser.UNSUPPORTED)) {
                return unsupported(text, "rule", null, null, day);
            }
            throw e;
        }

        long started = System.currentTimeMillis();
        Map<String, Object> facts = new LinkedHashMap<>();
        Map<String, Object> metricMap = new LinkedHashMap<>();
        List<AiDemoModels.Quote> quotes = new ArrayList<>();
        List<AiDemoModels.Source> sources = new ArrayList<>();
        Long productId = resolution.productId();
        String skuName = resolution.skuName();
        String alertStatus = null;
        Boolean tagDispersion = null;
        String status = "OK";
        String modelError = null;
        String question = text.trim();

        switch (resolution.intent()) {
            case OVERVIEW -> {
                DailyBundle bundle = buildFacts(resolution.start(), resolution.end(), null, null);
                metricMap.putAll(metricMap(bundle.today));
                facts.putAll(bundle.facts);
                quotes.addAll(bundle.quotes);
                tagDispersion = bundle.dispersion;
                sources.add(source("GET /api/dashboard/overview", queryMap(resolution.start(), resolution.end())));
                sources.add(source("GET /api/analysis/focus-points",
                        queryMap(resolution.start(), resolution.end(), "limit", 60)));
            }
            case SKU_STATUS -> {
                if (skuName != null || resolution.category() != null) {
                    MetricQuery q = skuName == null ? range(resolution.start(), resolution.end())
                            : skuScope(resolution.start(), resolution.end(), skuName);
                    applyCategory(q, resolution.category());
                    ViewModels.Overview overview = statisticsService.overview(q);
                    metricMap.putAll(metricMap(overview));
                    facts.put("sku", skuName);
                    facts.put("today", metricMap(overview));
                    List<ViewModels.FocusPoint> tags = negativeTags(q, 60);
                    tagDispersion = isDispersion(tags, overview == null ? 0L : nullSafe(overview.getBadCount()));
                    facts.put("negativeTags", focusFacts(tags));
                    facts.put("negativeTagCount", tags.size());
                    facts.put("tagDispersion", tagDispersion);
                    quotes.addAll(quotes(q));
                    sources.add(source("GET /api/dashboard/overview",
                            queryMap(resolution.start(), resolution.end(), "sku", skuName, "categoryId", q.getCategoryId())));
                    sources.add(source("GET /api/search/comments",
                            queryMap(resolution.start(), resolution.end(), "sku", skuName, "categoryId", q.getCategoryId(), "sentiment", -1, "size", 20)));
                } else {
                    DailyBundle bundle = buildFacts(resolution.start(), resolution.end(), null, null);
                    metricMap.putAll(metricMap(bundle.today));
                    facts.putAll(bundle.facts);
                    quotes.addAll(bundle.quotes);
                    tagDispersion = bundle.dispersion;
                    sources.add(source("GET /api/dashboard/ranking",
                            queryMap(resolution.start(), resolution.end(), "dimension", "sku")));
                }
                AiDemoModels.AlertBrief alert = alertFor(
                        alertsCovering(resolution.start(), resolution.end()), skuName);
                if (alert != null) {
                    metricMap.put("threshold", alert.getThreshold());
                    alertStatus = alert.getStatus();
                    facts.put("alertThreshold", alert.getThreshold());
                    facts.put("alertStatus", alert.getStatus());
                }
                sources.add(source("GET /api/alerts/records", queryMap(null, null, "page", 1, "size", 100,
                        "windowStart", resolution.start().toString(), "windowEnd", resolution.end().toString())));
            }
            case RANKING -> {
                // 排名问题必须按差评率重排：skuRanking 默认把「好」的排前面，
                // 直接取第 1 名会把问题最轻的商品当成答案（工具接口里也是同一处坑）。
                List<AiDemoModels.SkuStat> stats = skuStats(resolution.start(), resolution.end());
                Map<String, Integer> alertCounts = new LinkedHashMap<>();
                for (AiDemoModels.AlertBrief brief : alertsCovering(resolution.start(), resolution.end())) {
                    if (brief.getTargetName() != null) {
                        alertCounts.merge(brief.getTargetName(), 1, Integer::sum);
                    }
                }
                List<AiDemoModels.SkuStat> ranked = AiToolService.sortForMetric(stats, alertCounts, "badRate");
                AiDemoModels.SkuStat top = ranked.isEmpty() ? null : ranked.get(0);
                if (top == null) {
                    status = "NO_DATA";
                } else {
                    skuName = top.getSku();
                    productId = top.getProductId();
                    MetricQuery q = skuScope(resolution.start(), resolution.end(), skuName);
                    ViewModels.Overview overview = statisticsService.overview(q);
                    if (overview != null) {
                        metricMap.putAll(metricMap(overview));
                    }
                    facts.put("sku", skuName);
                    facts.put("today", metricMap);
                    List<Map<String, Object>> rankFacts = new ArrayList<>();
                    int rank = 1;
                    for (AiDemoModels.SkuStat stat : ranked) {
                        if (rank > 3) {
                            break;
                        }
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("rank", rank++);
                        item.put("sku", stat.getSku());
                        item.put("totalComments", stat.getTotal());
                        item.put("badCount", stat.getBadCount());
                        item.put("badRate", stat.getBadRate());
                        item.put("psi", stat.getPsi());
                        rankFacts.add(item);
                    }
                    facts.put("ranking", rankFacts);
                    List<ViewModels.FocusPoint> tags = negativeTags(q, 60);
                    tagDispersion = isDispersion(tags, overview == null ? 0L : nullSafe(overview.getBadCount()));
                    facts.put("negativeTags", focusFacts(tags));
                    facts.put("negativeTagCount", tags.size());
                    facts.put("tagDispersion", tagDispersion);
                    quotes.addAll(quotes(q));
                    AiDemoModels.AlertBrief alert = alertFor(
                            alertsCovering(resolution.start(), resolution.end()), skuName);
                    if (alert != null) {
                        metricMap.put("threshold", alert.getThreshold());
                        alertStatus = alert.getStatus();
                        facts.put("alertStatus", alert.getStatus());
                    }
                    sources.add(source("GET /api/dashboard/ranking", queryMap(resolution.start(),
                            resolution.end(), "dimension", "sku", "metric", "badRate", "limit", 3)));
                    sources.add(source("GET /api/search/comments", queryMap(resolution.start(),
                            resolution.end(), "sku", skuName, "sentiment", -1, "size", 20)));
                }
            }
            case TREND -> {
                MetricQuery trendQuery = range(resolution.start(), resolution.end());
                trendQuery.setPeriod("day");
                trendQuery.setPeriods((int) ChronoUnit.DAYS.between(resolution.start(), resolution.end()) + 1);
                List<ViewModels.TrendPoint> trend = statisticsService.trend(trendQuery);
                List<Map<String, Object>> trendFacts = new ArrayList<>();
                for (ViewModels.TrendPoint point : trend) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("period", point.getPeriod());
                    item.put("totalComments", point.getTotal());
                    item.put("badRate", point.getBadRate());
                    item.put("psi", point.getPsi());
                    trendFacts.add(item);
                }
                ViewModels.Overview current = statisticsService.overview(range(resolution.end(), resolution.end()));
                metricMap.putAll(metricMap(current));
                facts.put("trend", trendFacts);
                facts.put("today", metricMap(current));
                if (trend.size() >= 2) {
                    facts.put("fromPeriod", trend.get(0).getPeriod());
                    facts.put("fromBadRate", trend.get(0).getBadRate());
                }
                LocalDate previousDay = resolution.end().minusDays(1);
                if (!previousDay.isBefore(dataset.getStartDate())) {
                    ViewModels.Overview previous = statisticsService.overview(range(previousDay, previousDay));
                    facts.put("previous", metricMap(previous));
                    facts.put("previousRange", previousDay.toString());
                }
                if (resolution.end().isAfter(resolution.start())) {
                    sources.add(source("GET /api/dashboard/trend",
                            queryMap(resolution.start(), resolution.end(), "period", "day")));
                }
                sources.add(source("GET /api/dashboard/overview", queryMap(resolution.end(), resolution.end())));
            }
            case NEGATIVE_REASON -> {
                MetricQuery q = range(resolution.start(), resolution.end());
                q.setSentiment(-1);
                applyCategory(q, resolution.category());
                if (skuName != null) {
                    q.setSku(skuName);
                }
                PageResult<ViewModels.CommentView> page = commentService.page(q, resolution.keyword(), 1, 20);
                long matched = page == null ? 0L : page.getTotal();
                metricMap.put("matchedTotal", matched);
                metricMap.put("badCount", matched);
                if (matched == 0) {
                    status = "NO_DATA";
                }
                List<ViewModels.FocusPoint> tags = negativeTags(q, 60);
                tagDispersion = isDispersion(tags, matched);
                facts.put("matchedTotal", matched);
                facts.put("keyword", resolution.keyword());
                facts.put("sentiment", -1);
                facts.put("negativeTags", focusFacts(tags));
                facts.put("negativeTagCount", tags.size());
                facts.put("topNegativeCount", tags.isEmpty() ? 0L : nullSafe(tags.get(0).getNegativeCount()));
                facts.put("tagDispersion", tagDispersion);
                quotes.addAll(quotes(q));
                sources.add(source("GET /api/search/comments", queryMap(resolution.start(), resolution.end(),
                        "sentiment", -1, "size", 20)));
                sources.add(source("GET /api/analysis/focus-points",
                        queryMap(resolution.start(), resolution.end(), "limit", 60)));
            }
            case ALERT_FOLLOW -> {
                List<AiDemoModels.AlertBrief> alerts = alertsCovering(resolution.start(), resolution.end());
                boolean scanned = false;
                if (alerts.isEmpty()) {
                    try {
                        alertService.scan(resolution.end());
                        scanned = true;
                    } catch (BusinessException e) {
                        log.warn("ai.nl.scan rejected date={} message={}", resolution.end(), e.getMessage());
                    }
                    alerts = alertsCovering(resolution.start(), resolution.end());
                }
                AiDemoModels.AlertBrief alert = alerts.isEmpty() ? null : alerts.get(0);
                metricMap.put("alertCount", (long) alerts.size());
                if (alert != null) {
                    metricMap.put("metricValue", alert.getMetricValue());
                    metricMap.put("threshold", alert.getThreshold());
                    alertStatus = alert.getStatus();
                    if (!StringUtils.hasText(skuName)) {
                        skuName = alert.getTargetName();
                    }
                    productId = productIdOf(skuName);
                    MetricQuery q = range(resolution.start(), resolution.end());
                    if (StringUtils.hasText(alert.getTargetName())) {
                        q.setSku(alert.getTargetName());
                    }
                    List<ViewModels.FocusPoint> tags = negativeTags(q, 60);
                    ViewModels.Overview skuOverview = statisticsService.overview(q);
                    if (skuOverview != null) {
                        // 预警对象也要有当日四卡，否则回显只剩一条链接
                        metricMap.putAll(metricMap(skuOverview));
                    }
                    tagDispersion = isDispersion(tags, skuOverview == null ? 0L : nullSafe(skuOverview.getBadCount()));
                    // 预警问题也要带标签：否则模板只会说「接口未给出差评标签」，建议就没了依据
                    facts.put("negativeTags", focusFacts(tags));
                    facts.put("negativeTagCount", tags.size());
                    facts.put("tagDispersion", tagDispersion);
                    quotes.addAll(quotes(q));
                    sources.add(source("GET /api/search/comments", queryMap(resolution.start(), resolution.end(),
                            "sku", alert.getTargetName(), "sentiment", -1)));
                } else {
                    status = "NO_DATA";
                }
                facts.put("date", resolution.end().toString());
                facts.put("alerts", alertFacts(alerts));
                facts.put("alertCount", alerts.size());
                facts.put("quotes", quoteFacts(quotes));
                facts.put("quoteCount", quotes.size());
                if (scanned) {
                    sources.add(source("POST /api/alerts/scan", Map.of("scanDate", resolution.end().toString())));
                }
                sources.add(source("GET /api/alerts/records", queryMap(null, null, "page", 1, "size", 100,
                        "windowStart", resolution.start().toString(), "windowEnd", resolution.end().toString())));
            }
            default -> throw new BusinessException("不支持的意图");
        }

        if (metricMap.isEmpty() && "OK".equals(status)) {
            status = "NO_DATA";
        }
        // 上下文只作为参考字段：日期 / 商品已用于补全，这里让解释层知道用户在追问哪份研判
        if (context != null) {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("source", context.getSource());
            ctx.put("refId", context.getRefId());
            ctx.put("sku", context.getSku());
            ctx.put("date", context.getDate() == null ? null : context.getDate().toString());
            ctx.put("riskLevel", context.getRiskLevel());
            ctx.put("label", context.getLabel());
            facts.put("askContext", ctx);
        }

        // Java 先按已算好的数字写一份四段兜底：模型不可用（MODEL_UNAVAILABLE）时，
        // 面板仍要给出结论 / 依据 / 原因 / 建议和回显，而不是一片空白。
        Structured fallback = structuredTemplate(resolution.intent(),
                skuName == null ? resolution.category() : skuName, resolution.start(),
                resolution.end(), metricMap, facts, tagDispersion, alertStatus, status);
        // 规则库阈值先进 facts 白名单，下面的解释模型写「40%」「3 条」时才不会被丢掉。
        // 正向提问（「好评在夸什么」）不触发负向动作：建议只能挂在差评标签上。
        boolean praiseAsk = question.contains("好评") || question.contains("夸")
                || question.contains("满意") || question.contains("点赞");
        ActionPlaybookService.PlaybookResult playbook = praiseAsk ? null
                : playbookFor(resolution.start(), resolution.end(),
                skuName, resolution.category(), status, facts);

        String headline = null;
        List<String> points = new ArrayList<>();
        List<String> evidencePoints = new ArrayList<>();
        List<String> causes = new ArrayList<>();
        List<AiDemoModels.AnswerAction> actions = new ArrayList<>();
        String riskLevel = null;
        String answerText = "";
        boolean corrected = false;
        String provider = "java";
        String impact = null;
        boolean usePort = allowModel && viaPort();
        if ("OK".equals(status)) {
            Narrative narrative = usePort
                    ? narrate("QA", resolution.intent(), question, null, skuName,
                    resolution.start(), resolution.end(), facts)
                    : null;
            if (narrative != null) {
                provider = narrative.provider();
                if ("OK".equals(narrative.status())) {
                    headline = narrative.headline();
                    points = narrative.points();
                    evidencePoints = narrative.evidencePoints();
                    causes = narrative.causes();
                    impact = narrative.impact();
                    actions = narrative.actions();
                    riskLevel = narrative.riskLevel();
                    answerText = narrative.text();
                    corrected = narrative.corrected();
                } else {
                    status = "MODEL_UNAVAILABLE";
                    modelError = narrative.error();
                }
            }
        }

        // 模型漏写的段用兜底补齐，但风险等级取「更严重」的那个：
        // 模型把 60% 差评率写成 low 时，界面不能跟着降级。
        String conclusion = StringUtils.hasText(headline) ? headline : fallback.conclusion();
        riskLevel = worseRisk(riskLevel, fallback.riskLevel());
        if (evidencePoints.isEmpty()) {
            evidencePoints = fallback.evidence();
        }
        if (causes.isEmpty()) {
            causes = fallback.causes();
        }
        if (actions.isEmpty()) {
            actions = fallback.actions();
        }
        if (!StringUtils.hasText(answerText)) {
            answerText = String.join(" ", evidencePoints);
        }
        // 模型偶尔把 facts 的键当成文案（「change 中 ，priorityBadRate 为 60.0」「dayTags 显示…」）。
        // 这种句子会把接口结构漏给用户，宁可退回规则模板的组织方式，也不照原样展示。
        if (looksLikeFieldDump(answerText)) {
            List<String> clean = new ArrayList<>();
            clean.add(fallback.conclusion());
            clean.addAll(fallback.evidence());
            answerText = String.join(" ", clean);
            corrected = true;
        }
        answerText = humanize(answerText);
        if (!StringUtils.hasText(impact)) {
            impact = fallback.impact();
        }
        List<String> sourceLines = new ArrayList<>();
        for (AiDemoModels.Source src : sources) {
            sourceLines.add(renderSource(src));
        }
        // 规则备用回答也不能把品类结论附上全盘图；保留该品类的来源和结论。
        AiDemoModels.EvidenceBlock evidence = resolution.category() != null ? null : evidenceAssembler.build(resolution.intent().name(),
                skuName, resolution.start(), resolution.end(), metricMap, quotes, sourceLines);
        String adviceDisclaimer = null;
        if (playbook != null && playbook.hasActions()) {
            // 规则链路直接采用选择器截断后的清单：旧模板里的「品类运营 / 质检」不能再残留。
            actions = playbook.actions();
            adviceDisclaimer = ActionPlaybookService.ADVICE_DISCLAIMER;
            evidence = attachPlaybook(evidence, playbook);
            // 原因段必须能对上建议依据：安全类要点名，分散要说明，模型那句
            // 「接口未给出标签」在规则库已确认标签时是错的，直接丢。
            // 品类合计时模型看到的可能是全盘 facts，直接用规则库的品类归类，免得原因与建议对不上。
            causes = playbook.sku() == null && StringUtils.hasText(playbook.category())
                    ? playbookCauses(playbook) : mergeCauses(causes, playbook);
        }

        log.info("ai.nl intent={} range={}..{} status={} corrected={} provider={} elapsedMs={}",
                resolution.intent(), resolution.start(), resolution.end(), status, corrected, provider,
                System.currentTimeMillis() - started);

        return AiDemoModels.NlResponse.builder()
                .intent(resolution.intent().name())
                .utterance(question)
                .question(question)
                .metrics(metricMap)
                .headline(conclusion)
                .conclusion(conclusion)
                .riskLevel(riskLevel)
                .evidencePoints(evidencePoints)
                .causes(causes)
                .impact(impact)
                .actions(actions)
                .evidence(evidence)
                .points(points.isEmpty() ? compatPoints(evidencePoints, causes, actions) : points)
                .answerText(answerText)
                .quotes(quotes)
                .sources(sources)
                .corrected(corrected)
                .status(status)
                .modelError(modelError)
                .provider("rule")
                .explanationProvider(provider)
                .toolCalls(List.of())
                .suggestedQuestions(List.of())
                .disclaimer(QA_DISCLAIMER)
                .adviceDisclaimer(adviceDisclaimer)
                .productId(productId)
                .skuName(skuName)
                .windowStart(resolution.start().toString())
                .windowEnd(resolution.end().toString())
                .alertStatus(alertStatus)
                .tagDispersion(tagDispersion)
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 带上下文的意图识别：只有「用户没点商品、问的是这份研判」时才用 context.sku 补问法。
     * 用户明确说了别的商品 / 日期，以用户为准；「什么商品问题严重」这类全盘问题不补。
     */
    private AiIntentResolver.Resolution resolveWithContext(String text, ViewModels.DatasetView dataset,
                                                           LocalDate day, AiDemoModels.AskContext context) {
        List<Product> products = productRepository.findAll();
        // 旧引擎自己解析出来的是「一个范围」，G2 冻结的是「另一个范围」——这就是同一问题两套数字的来源。
        // 上下文里带了 from/to（V2 冻结后传下来的）时，一律以它为准，意图/商品识别照旧。
        // 注意：必须在解析**之前**把窗口传进去。先按问句算一遍再覆盖，
        // 「最近 7 天」会先按窗末日倒推 7 天去校验，单日范围（11-04）直接变成 10-29 报越界。
        LocalDate[] pinned = context != null && context.getFrom() != null && context.getTo() != null
                ? new LocalDate[]{context.getFrom(), context.getTo()} : null;
        try {
            AiIntentResolver.Resolution r = AiIntentResolver.resolve(text, day,
                    dataset.getStartDate(), dataset.getEndDate(), products, pinned);
            if (r.skuName() == null) {
                String category = currentCategoryNames().stream().filter(text::contains)
                        .max(java.util.Comparator.comparingInt(String::length)).orElse(r.category());
                r = new AiIntentResolver.Resolution(r.intent(), r.start(), r.end(), r.skuName(),
                        r.productId(), r.keyword(), category);
            }
            boolean scopeAsk = text.contains("什么商品") || text.contains("整体") || text.contains("全盘");
            if (r.skuName() == null && r.category() == null && !scopeAsk
                    && context != null && StringUtils.hasText(context.getSku())) {
                try {
                    AiIntentResolver.Resolution withSku = AiIntentResolver.resolve(text + " " + context.getSku(),
                            day, dataset.getStartDate(), dataset.getEndDate(), products, pinned);
                    if (withSku.skuName() != null) {
                        return pinnedRange(withSku, context);
                    }
                } catch (BusinessException ignored) {
                    // 补商品后仍识别不了就用原结果，不让上下文把问题变坏
                }
            }
            return pinnedRange(r, context);
        } catch (BusinessException e) {
            if (context != null && StringUtils.hasText(context.getSku())) {
                return pinnedRange(AiIntentResolver.resolve(text + " " + context.getSku(), day,
                        dataset.getStartDate(), dataset.getEndDate(), products, pinned), context);
            }
            throw e;
        }
    }

    /**
     * 用 G2 冻结的窗口覆盖意图解析出的窗口。
     *
     * <p>只覆盖时间，不覆盖商品和意图：商品由 G2 的目录解析决定（更权威），
     * 意图决定走哪段取数逻辑（不影响范围）。这样「规则引擎」和「L6 指标」查的是同一天，
     * 图表/证据才有资格进入可信交付。
     */
    private AiIntentResolver.Resolution pinnedRange(AiIntentResolver.Resolution r, AiDemoModels.AskContext context) {
        if (r == null || context == null || context.getFrom() == null || context.getTo() == null) {
            return r;
        }
        if (context.getFrom().isAfter(context.getTo())) {
            return r;
        }
        return new AiIntentResolver.Resolution(r.intent(), context.getFrom(), context.getTo(),
                r.skuName(), r.productId(), r.keyword(), r.category());
    }

    // ------------------------------------------------------------------ 四段结构兜底

    /** 四段兜底结果：只在模型缺段或不可用时使用，数字全部来自本轮 metricMap / facts。 */
    private record Structured(String conclusion, String riskLevel, List<String> evidence,
                              List<String> causes, String impact, List<AiDemoModels.AnswerAction> actions) {
    }

    /**
     * 规则链路 / 模板回退的四段回答。文案只描述本轮已经算出来的数字，
     * 不在这里重算差评率或 PSI，免得和回显卡片的数字打架。
     */
    private Structured structuredTemplate(AiIntentResolver.Intent intent, String skuName,
                                          LocalDate start, LocalDate end, Map<String, Object> metricMap,
                                          Map<String, Object> facts, Boolean dispersion,
                                          String alertStatus, String status) {
        String window = start.equals(end) ? end.toString() : start + " 至 " + end;
        String target = StringUtils.hasText(skuName) ? skuName : "全盘";
        Double total = num(metricMap.get("totalComments"));
        Double bad = num(metricMap.get("badCount"));
        Double badRate = num(metricMap.get("badRate"));
        Double psi = num(metricMap.get("psi"));
        List<String> evidence = new ArrayList<>();
        List<String> causes = new ArrayList<>();
        List<AiDemoModels.AnswerAction> actions = new ArrayList<>();

        if ("NO_DATA".equals(status) || (total == null && bad == null && badRate == null)) {
            evidence.add("统计接口在 " + window + " 没有返回可用的评论总量或差评数。");
            causes.add("接口未给出差评标签，无法判断主要槽点。");
            actions.add(action("相关同学", "medium", "核对统计日期与扫描任务，数据齐备后再看这一窗口。"));
            return new Structured(window + "，" + target + "没有可用的统计数字，这一轮不做推断。",
                    null, evidence, causes, "数据不全，暂不判断影响；先补齐统计再研判。", actions);
        }

        String risk = riskLevelOf(badRate, psi, alertStatus);
        if (badRate != null || psi != null) {
            if (total != null && bad != null) {
                evidence.add(String.format("%s %s 共 %s 条评论，其中差评 %s 条，差评率 %s。",
                        window, target, fmt(total), fmt(bad), pctText(badRate)));
            } else if (total != null) {
                evidence.add(String.format("%s %s 共 %s 条评论。", window, target, fmt(total)));
            }
            if (psi != null) {
                evidence.add("按口径计算，PSI 为 " + fmt(Math.round(psi * 100) / 100d) + "，不含中评。");
            }
        }
        List<Map<String, Object>> tags = maps(facts.get("negativeTags"));
        if (!tags.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < Math.min(2, tags.size()); i++) {
                Object name = tags.get(i).get("tagName");
                if (name != null) {
                    names.add(String.valueOf(name));
                }
            }
            if (!names.isEmpty()) {
                causes.add("差评主要集中在「" + String.join("」「", names) + "」。");
            }
            if (Boolean.TRUE.equals(dispersion)) {
                causes.add("当日差评点分散，不宜归因为单一槽点。");
            }
        } else {
            causes.add("接口未给出差评标签，无法判断主要槽点。");
        }

        String conclusion;
        switch (intent) {
            case RANKING -> {
                conclusion = String.format("%s，问题最集中的商品是%s：当日差评率 %s（%s / %s），PSI 为 %s。",
                        window, target, pctText(badRate), fmt(bad), fmt(total), psi == null ? "无" : fmt(round2(psi)));
                actions.add(action("运营", risk, "当天核查" + target + " 的主要差评标签，对照宣传口径与配方说明。"));
                actions.add(action("客服", "medium", "对差评里的敏感肌、刺激类投诉先行安抚，并记录可复核的使用情况。"));
            }
            case SKU_STATUS -> {
                conclusion = String.format("%s，%s 共 %s 条评论，差评 %s 条，差评率 %s。",
                        window, target, fmt(total), fmt(bad), pctText(badRate));
                actions.add(action("运营", risk, "对照本周差评原话与标签，先处理占比最高的槽点。"));
            }
            case TREND -> {
                conclusion = String.format("%s，%s 的差评率为 %s，PSI 为 %s。",
                        window, target, pctText(badRate), psi == null ? "无" : fmt(round2(psi)));
                actions.add(action("运营", risk, "结合近几日差评率走势，判断是单日波动还是持续上升。"));
            }
            case NEGATIVE_REASON -> {
                Double matched = num(metricMap.get("matchedTotal"));
                conclusion = String.format("%s，%s 匹配到差评 %s 条%s。", window, target, fmt(matched),
                        tags.isEmpty() ? "，接口未给出标签分布" : "，槽点见下方标签分布");
                actions.add(action("客服", "medium", "按标签挑出高频原话，统一话术后再回复同类投诉。"));
                actions.add(action("品控", "medium", "核对高频槽点是否集中在同一批次或同一原料。"));
            }
            case ALERT_FOLLOW -> {
                Double alertCount = num(metricMap.get("alertCount"));
                conclusion = String.format("%s，%s 覆盖 %s 条预警%s。", window, target, fmt(alertCount),
                        "RESOLVED".equalsIgnoreCase(alertStatus) ? "，其中已解决" : "");
                actions.add(action("运营", risk, "按预警对象逐个核对当日差评，已解决的不要重复当待办。"));
            }
            default -> {
                conclusion = String.format("%s，全盘共 %s 条评论，差评 %s 条，差评率 %s，PSI 为 %s。",
                        window, fmt(total), fmt(bad), pctText(badRate), psi == null ? "无" : fmt(round2(psi)));
                actions.add(action("相关同学", risk, "先看差评最集中的商品，再决定处置顺序。"));
            }
        }
        return new Structured(conclusion, risk, evidence, causes, impactText(facts, dispersion, alertStatus), actions);
    }

    /**
     * 影响段模板：说明不处理会怎样。已解决预警不能写成风险解除——指标仍越线时要明说。
     * 只描述本轮 facts 能支撑的后果，不做医疗诊断或功效承诺。
     */
    private String impactText(Map<String, Object> facts, Boolean dispersion, String alertStatus) {
        boolean safety = false;
        for (Map<String, Object> tag : maps(facts.get("negativeTags"))) {
            String name = String.valueOf(tag.get("tagName"));
            if (name.contains("使用耐受")) {
                safety = true;
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        if (safety) {
            sb.append("使用耐受负向属于安全类，若继续出现可能扩大为批次级风险，应优先回访并核查批次。");
        } else {
            sb.append("若不处理，同类负向会继续拉低 PSI，问题可能扩散到更多商品。");
        }
        if (Boolean.TRUE.equals(dispersion)) {
            sb.append("差评点分散，单点整改很难立刻见效，需要并行推进。");
        }
        if (StringUtils.hasText(alertStatus) && alertStatus.toUpperCase(Locale.ROOT).contains("RESOLVED")) {
            sb.append("预警记录当前为已解决，但风险按差评率与 PSI 计算，仍需完成闭环并用观察窗确认差评率回落。");
        }
        return sb.toString();
    }

    /**
     * 风险等级口径（文档 §5.4）：差评率 ≥ 50 或 PSI < 0 或存在未解决预警为 high；
     * 差评率 ≥ 30 或 PSI < 30 为 medium；其余有数据为 low。
     */
    String riskLevelOf(Double badRate, Double psi, String alertStatus) {
        boolean unresolvedAlert = StringUtils.hasText(alertStatus)
                && !alertStatus.toUpperCase(Locale.ROOT).contains("RESOLVED")
                && !alertStatus.contains("已解决");
        if ((badRate != null && badRate >= 50) || (psi != null && psi < 0) || unresolvedAlert) {
            return "high";
        }
        if ((badRate != null && badRate >= 30) || (psi != null && psi < 30)) {
            return "medium";
        }
        if (badRate == null && psi == null) {
            return null;
        }
        return "low";
    }

    /** 取两者中更严重的风险等级，避免模型把明显负向的窗口写成 low。 */
    private String worseRisk(String a, String b) {
        List<String> order = List.of("low", "medium", "high");
        if (!StringUtils.hasText(a)) {
            return StringUtils.hasText(b) ? b : null;
        }
        if (!StringUtils.hasText(b)) {
            return a;
        }
        return order.indexOf(a) >= order.indexOf(b) ? a : b;
    }

    /** 旧展示路径用的三条要点：依据第一条、原因第一条、建议第一条。 */
    private List<String> compatPoints(List<String> evidence, List<String> causes,
                                      List<AiDemoModels.AnswerAction> actions) {
        List<String> points = new ArrayList<>();
        if (evidence != null && !evidence.isEmpty()) {
            points.add(evidence.get(0));
        }
        if (causes != null && !causes.isEmpty()) {
            points.add(causes.get(0));
        }
        if (actions != null && !actions.isEmpty()) {
            points.add(actions.get(0).getText());
        }
        return points;
    }

    /** DTO → 领域动作：结构化字段原样带过来，规则库白名单校验要靠 actionId。 */
    private AiDemoModels.AnswerAction fromDto(com.xiaomi.eagle.platform.ai.AnswerActionDto dto, String text) {
        return AiDemoModels.AnswerAction.builder()
                .actionId(dto.getActionId())
                .layer(dto.getLayer())
                .layerLabel(dto.getLayerLabel())
                .categoryId(dto.getCategoryId())
                .categoryName(dto.getCategoryName())
                .title(dto.getTitle())
                .owner(StringUtils.hasText(dto.getOwner()) ? dto.getOwner() : "相关同学")
                .priority(normalizePriority(dto.getPriority()))
                .text(text)
                .triggerReason(dto.getTriggerReason())
                .watchMetric(dto.getWatchMetric())
                .expectedEffect(dto.getExpectedEffect())
                .riskNote(dto.getRiskNote())
                .build();
    }

    // ------------------------------------------------------------------ 运营建议规则库

    /**
     * 取本轮的建议清单。status 不是 OK（无数据 / 拒答）时直接不给动作，
     * 免得「没有差评」的回答下面挂一张跟进卡。
     *
     * <p>阈值同时塞进 facts：模型与模板要写「40%」「3 条」时，得先在本轮数字白名单里，
     * 否则会被 scrub 掉，回答看起来像少了半句。
     */
    private ActionPlaybookService.PlaybookResult playbookFor(LocalDate start, LocalDate end, String skuName,
                                                             String category, String status,
                                                             Map<String, Object> facts) {
        if (!"OK".equals(status) || start == null || end == null) {
            return null;
        }
        // 只问品类（如「口红差评」）时按品类合计算，不要拿全盘第 1 名再叠品类过滤，
        // 那样 sku 与品类互相矛盾，窗口会变成 0 条。都没点名才按差评率取第 1 名。
        String target;
        if (StringUtils.hasText(skuName)) {
            target = skuName;
        } else if (StringUtils.hasText(category)) {
            target = null;
        } else {
            target = actionPlaybookService.topSku(start, end);
        }
        try {
            ActionPlaybookService.PlaybookResult result =
                    actionPlaybookService.select(start, end, target, category);
            // 商品与品类互斥时会过滤成 0 条（例如问答里既有「粉底液」又兜底成精华A）：
            // 这时退回品类合计，宁可给品类级建议，也不要整段空着。
            if (StringUtils.hasText(category) && target != null
                    && (result.totalComments() == null || result.totalComments() == 0)) {
                result = actionPlaybookService.select(start, end, null, category);
            }
            if (facts != null && result.thresholds() != null) {
                facts.put("playbookThresholds", result.thresholds());
            }
            return result;
        } catch (BusinessException e) {
            log.warn("ai.playbook rejected sku={} message={}", target, e.getMessage());
            return null;
        }
    }

    /** 把跟进卡挂到回显块上；原块为空（例如只有链接）时也要能挂住，不能被丢掉。 */
    private AiDemoModels.EvidenceBlock attachPlaybook(AiDemoModels.EvidenceBlock block,
                                                      ActionPlaybookService.PlaybookResult playbook) {
        if (playbook == null || !playbook.hasActions()) {
            return block;
        }
        AiDemoModels.EvidenceBlock target = block != null ? block : AiDemoModels.EvidenceBlock.builder()
                .skuName(playbook.sku())
                .windowStart(playbook.windowStart())
                .windowEnd(playbook.windowEnd())
                .metrics(List.of())
                .charts(List.of())
                .quotes(List.of())
                .sources(List.of())
                .links(List.of())
                .build();
        target.setActionFollowups(playbook.followups());
        target.setDisclaimer(ActionPlaybookService.ADVICE_DISCLAIMER);
        return target;
    }

    /**
     * agent 路径的动作：以规则库清单为白名单。
     * 模型可以少给，但不能自创 actionId、也不能改部门 / 层 / 优先级；
     * 过滤后一条不剩时，直接用 Java 清单，而不是把模型编的动作展示出来。
     */
    private List<AiDemoModels.AnswerAction> pickFromPlaybook(List<AiDemoModels.AnswerAction> modelActions,
                                                             ActionPlaybookService.PlaybookResult playbook) {
        if (playbook == null || !playbook.hasActions()) {
            return modelActions;
        }
        Map<String, AiDemoModels.AnswerAction> official = new LinkedHashMap<>();
        for (AiDemoModels.AnswerAction action : playbook.actions()) {
            official.put(action.getActionId(), action);
        }
        List<AiDemoModels.AnswerAction> picked = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AiDemoModels.AnswerAction action : modelActions) {
            if (action.getActionId() == null || !official.containsKey(action.getActionId())) {
                continue;
            }
            if (seen.add(action.getActionId())) {
                picked.add(official.get(action.getActionId()));
            }
        }
        return picked.isEmpty() ? playbook.actions() : picked;
    }

    /**
     * 原因分析兜底：只写当日真实出现的标签与条数，安全类单独点名。
     * 分散时补一句「不宜归因于单一槽点」，与建议里的观察项口径一致。
     */
    private List<String> playbookCauses(ActionPlaybookService.PlaybookResult playbook) {
        List<String> causes = new ArrayList<>();
        for (ActionPlaybookService.CategoryStat stat : playbook.categoryStats()) {
            if (!stat.triggered() || stat.count() <= 0) {
                continue;
            }
            causes.add(stat.safety() ? safetyCause(stat) : categoryCause(stat));
            if (causes.size() >= 3) {
                break;
            }
        }
        if (playbook.tagDispersion()) {
            causes.add("当日差评点分散，不宜归因于单一槽点。");
        }
        return causes;
    }

    /**
     * 模型给的原因 + 规则库校验：安全类必须出现，分散必须说明。
     * 为什么不是整段替换：模型的原话往往更好读，但漏掉安全类就等于漏掉 P0 依据。
     */
    private List<String> mergeCauses(List<String> causes, ActionPlaybookService.PlaybookResult playbook) {
        List<String> kept = new ArrayList<>();
        for (String cause : causes == null ? List.<String>of() : causes) {
            if (!StringUtils.hasText(cause)) {
                continue;
            }
            // 规则库已按标签算出分布，这句话与事实相反
            if (cause.contains("未给出") || cause.contains("无法判断主要槽点")) {
                continue;
            }
            kept.add(cause);
        }
        ActionPlaybookService.CategoryStat safety = playbook.categoryStats().stream()
                .filter(stat -> stat.safety() && stat.triggered() && stat.count() > 0)
                .findFirst().orElse(null);
        // 只列在「分散标签」里不算点名：安全类要有自己的原因句，否则 P0 建议看起来没有依据。
        if (safety != null && kept.stream().noneMatch(
                item -> item.contains("安全") || item.contains("刺痛") || item.contains("泛红"))) {
            kept.add(0, safetyCause(safety));
        }
        if (playbook.tagDispersion()
                && kept.stream().noneMatch(item -> item.contains("分散") || item.contains("单一"))) {
            kept.add("差评点分散，不宜归因于单一槽点。");
        }
        if (kept.isEmpty()) {
            return playbookCauses(playbook);
        }
        return kept.size() > 3 ? new ArrayList<>(kept.subList(0, 3)) : kept;
    }

    private String safetyCause(ActionPlaybookService.CategoryStat stat) {
        String tags = stat.tags().stream()
                .map(tag -> tag.tagName() + " " + tag.count() + " 条")
                .collect(Collectors.joining("、"));
        return "安全相关：" + tags + "，原文为主诉刺痛 / 泛红并已停止使用，需优先处理。";
    }

    private String categoryCause(ActionPlaybookService.CategoryStat stat) {
        String tags = stat.tags().stream()
                .map(tag -> tag.tagName() + " " + tag.count() + " 条")
                .collect(Collectors.joining("、"));
        return stat.categoryName() + "：" + tags + "，占当日差评 "
                + ActionPlaybookService.fmt(stat.share()) + "%。";
    }

    private AiDemoModels.AnswerAction action(String owner, String priority, String text) {
        return AiDemoModels.AnswerAction.builder()
                .owner(owner)
                .priority(normalizePriority(priority))
                .text(text)
                .build();
    }

    /** 来源行只留「接口 + 参数」，不输出主机名、Header 和令牌。 */
    private String renderSource(AiDemoModels.Source source) {
        if (source == null || !StringUtils.hasText(source.getApi())) {
            return "";
        }
        String query = source.getQuery() == null || source.getQuery().isEmpty() ? ""
                : source.getQuery().entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining(", ", "(", ")"));
        return source.getApi() + query;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> maps(Object value) {
        if (value instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    out.add((Map<String, Object>) map);
                }
            }
            return out;
        }
        return List.of();
    }

    private Double num(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof CharSequence s) {
            try {
                return Double.parseDouble(s.toString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    String fmt(Double value) {
        if (value == null) {
            return "无";
        }
        return Math.abs(value - Math.rint(value)) < 1e-9
                ? String.valueOf(value.longValue()) : String.format(Locale.ROOT, "%.2f", value);
    }

    /** 与类里已有的 pct(...) 区分：这里返回「无」而不是空串，模板句子里要能直接读。 */
    String pctText(Double value) {
        return value == null ? "无" : String.format(Locale.ROOT, "%.2f%%", value);
    }

    Double round2(Double value) {
        return value == null ? null : Math.round(value * 100d) / 100d;
    }

    // ------------------------------------------------------------------ agent（工具调用）链路

    /**
     * 把原话 + 数据边界 + 商品清单交给 AgentScope，由模型决定调哪个只读工具。
     * 返回 null 表示「本轮不可用，请回退规则链路」。
     *
     * <p>为什么 Java 还要再校验一次数字：Python 已经用本轮工具 data 过滤过，
     * 但模型输出是外部输入，Java 这一层是最后一道闸门 —— 校验空就整轮回退，
     * 绝不把「看起来合理」的数字放给前端。
     */
    /**
     * 路由链路主流程：先出任务单，再按结论分支。
     *
     * <p>NEEDS_CLARIFICATION / UNSUPPORTED 都不调用任何工具，也不占模型预算的第二轮；
     * READY 才进入受控分析，最后按「证据 + 草稿」核对每个任务是否真的完成，
     * 未完成就明确标 PARTIAL 并列出缺哪一项，不静默漏答。
     */
    private AiDemoModels.NlResponse routedAsk(String text, ViewModels.DatasetView dataset, LocalDate day,
                                              AiDemoModels.AskContext context, String history,
                                              AiRunContext ctx, com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute pending) {
        com.xiaomi.eagle.ai.routing.RouteModels.RouteInput input = routeInput(text, dataset, day, context, pending);
        com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan plan;
        try {
            plan = routingService.route(input, ctx);
        } catch (com.xiaomi.eagle.ai.conversation.AiRunCoordinator.CancelledException e) {
            throw e;
        }
        if (plan.decision() == com.xiaomi.eagle.ai.routing.RouteModels.Decision.NEEDS_CLARIFICATION) {
            return routeOnly(plan, text, day, ctx, "NEEDS_CLARIFICATION");
        }
        if (plan.decision() == com.xiaomi.eagle.ai.routing.RouteModels.Decision.UNSUPPORTED) {
            return routeOnly(plan, text, day, ctx, "UNSUPPORTED");
        }
        AiDemoModels.NlResponse answer = runCoordinator.execute(ctx,
                c -> agentAsk(text, dataset, day, history, c, plan),
                c -> null);
        if (ctx.cancelled()) {
            throw new com.xiaomi.eagle.ai.conversation.AiRunCoordinator.CancelledException("已取消");
        }
        if (answer == null) {
            // 分析模型失败但工具可能已取到部分证据：只展示"查到了什么"，不编造结论。
            return partialFromEvidence(plan, text, day, ctx);
        }
        com.xiaomi.eagle.ai.routing.RouteModels.RouteCoverage coverage = coverageChecker.check(
                plan, ctx.evidence(), answer.getTaskEvidence());
        answer.setRoute(com.xiaomi.eagle.ai.routing.RoutingService.view(plan, coverage));
        if (coverage.coverage() != com.xiaomi.eagle.ai.routing.RouteModels.Coverage.COMPLETE) {
            answer.setStatus("PARTIAL");
            String missing = coverage.incomplete().stream()
                    .map(t -> t.type().label()).distinct().toList().toString();
            // 措辞要跟事实一致：查到事实但没盖住全部任务，不能说成"什么都没查到"，
            // 也不能把没覆盖的任务说成完成。
            String note;
            if (coverage.coverage() == com.xiaomi.eagle.ai.routing.RouteModels.Coverage.NONE) {
                note = answer.getAnswerText() == null || answer.getAnswerText().isBlank()
                        ? "本轮没有完成任何可校验的任务。"
                        : "这次只查到部分事实，还没有覆盖你要的分析；未完成："
                          + missing.replace("[", "").replace("]", "") + "。";
            } else {
                note = "本次只完成了部分任务，未完成：" + missing.replace("[", "").replace("]", "") + "。";
            }
            answer.setAnswerText(note + (answer.getAnswerText() == null ? "" : answer.getAnswerText()));
            answer.setHeadline(note + (answer.getHeadline() == null ? "" : answer.getHeadline()));
            answer.setModelError(answer.getModelError() == null ? "ROUTE_PARTIAL" : answer.getModelError());
        }
        return answer;
    }

    /** 澄清/不支持：不取数、不打工具，返回 Java 生成的追问或能力说明。 */
    private AiDemoModels.NlResponse routeOnly(com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan plan,
                                              String text, LocalDate day, AiRunContext ctx, String status) {
        String message = plan.clarificationQuestion() == null
                ? "这个问题我暂时没法给出有依据的回答。" : plan.clarificationQuestion();
        com.xiaomi.eagle.ai.routing.RouteModels.RouteCoverage coverage =
                new com.xiaomi.eagle.ai.routing.RouteModels.RouteCoverage(
                        com.xiaomi.eagle.ai.routing.RouteModels.Coverage.NONE,
                        plan.tasks().stream().map(t -> new com.xiaomi.eagle.ai.routing.RouteModels.TaskCoverage(
                                t.id(), t.type(), com.xiaomi.eagle.ai.routing.RouteModels.TaskState.NOT_COMPLETED,
                                List.of())).toList());
        return AiDemoModels.NlResponse.builder()
                .intent(plan.primaryType() == null ? status : plan.primaryType().name())
                .utterance(text)
                .question(text)
                .metrics(Map.of())
                .headline(message)
                .conclusion(message)
                .points(List.of())
                .evidencePoints(List.of())
                .answerText(message)
                .status(status)
                .provider(plan.routeSource() == com.xiaomi.eagle.ai.routing.RouteModels.RouteSource.MODEL
                        ? "agent" : "rule")
                .explanationProvider("router")
                .toolCalls(List.of())
                .suggestedQuestions(AiQueryParser.SUGGESTED_QUESTIONS)
                .disclaimer(QA_DISCLAIMER)
                .route(com.xiaomi.eagle.ai.routing.RoutingService.view(plan, coverage))
                .pendingRoute(pendingOf(plan, ctx))
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 分析失败但已有证据：只列出"查了什么、覆盖哪段"，不写任何未经校验的结论或数字。
     * 这样用户能看到部分进展，也不会把模型未完成说成完成。
     */
    private AiDemoModels.NlResponse partialFromEvidence(com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan plan,
                                                        String text, LocalDate day, AiRunContext ctx) {
        List<String> lines = ctx.evidence().items().stream()
                .map(item -> item.tool() + "（" + String.valueOf(item.arguments().getOrDefault("startDate", ""))
                        + " ~ " + String.valueOf(item.arguments().getOrDefault("endDate", "")) + "）")
                .distinct().toList();
        String message = lines.isEmpty()
                ? "本次没能完成受控查询，请稍后用新的请求重试，或把问题缩小到一个商品/一天。"
                : "模型未能写出可校验的结论，但已完成的只读查询：" + String.join("、", lines) + "。请重试。";
        com.xiaomi.eagle.ai.routing.RouteModels.RouteCoverage coverage = coverageChecker.check(
                plan, ctx.evidence(), Map.of());
        return AiDemoModels.NlResponse.builder()
                .intent(plan.primaryType() == null ? "UNSUPPORTED" : plan.primaryType().name())
                .utterance(text)
                .question(text)
                .metrics(Map.of())
                .headline(message)
                .conclusion(message)
                .points(List.of())
                .evidencePoints(lines)
                .answerText(message)
                .status("PARTIAL")
                .modelError("ANALYSIS_UNAVAILABLE")
                .provider("agent")
                .explanationProvider("template")
                .toolCalls(List.of())
                .suggestedQuestions(AiQueryParser.SUGGESTED_QUESTIONS)
                .disclaimer(QA_DISCLAIMER)
                .route(com.xiaomi.eagle.ai.routing.RoutingService.view(plan, coverage))
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /** 组装路由输入：目录与日期来自 Java，客户端 context 只当页面提示。 */
    private com.xiaomi.eagle.ai.routing.RouteModels.RouteInput routeInput(
            String text, ViewModels.DatasetView dataset, LocalDate day,
            AiDemoModels.AskContext context,
            com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute pending) {
        List<com.xiaomi.eagle.ai.routing.RouteModels.ProductRef> products = new ArrayList<>();
        for (com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef ref : agentProducts()) {
            products.add(new com.xiaomi.eagle.ai.routing.RouteModels.ProductRef(ref.getProductId(),
                    ref.getSkuName(), ref.getCategory(),
                    ref.getAliases() == null ? List.of() : ref.getAliases()));
        }
        String pageSku = context == null ? null : context.getSku();
        String basisSource = pageSku != null && !pageSku.isBlank() ? "PAGE_CONTEXT" : "REQUEST";
        return new com.xiaomi.eagle.ai.routing.RouteModels.RouteInput(
                text, day, basisSource,
                dataset.getStartDate(), dataset.getEndDate(), dataset.getDefaultScanDate(),
                products, currentCategoryNames(), pending, pageSku);
    }

    /** 待澄清元信息：只存业务字段与版本，不含推理/提示词/凭据。 */
    private Map<String, Object> pendingOf(com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan plan,
                                          AiRunContext ctx) {
        if (plan.decision() != com.xiaomi.eagle.ai.routing.RouteModels.Decision.NEEDS_CLARIFICATION) {
            return null;
        }
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("requestId", ctx.requestId());
        pending.put("routerVersion", plan.routerVersion());
        pending.put("datasetVersion", currentDataset(null) == null
                ? null : currentDataset(null).getDatasetVersion());
        pending.put("createdAt", java.time.Instant.now().toString());
        pending.put("missingFields", plan.missingFields().stream().map(Enum::name).toList());
        pending.put("reasonCode", plan.reasonCode());
        pending.put("tasks", plan.types().stream().map(Enum::name).toList());
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("scopeKind", plan.scope().scopeKind().name());
        scope.put("sku", plan.scope().canonicalSku());
        scope.put("category", plan.scope().canonicalCategory());
        scope.put("startDate", plan.scope().startDate() == null ? null : plan.scope().startDate().toString());
        scope.put("endDate", plan.scope().endDate() == null ? null : plan.scope().endDate().toString());
        pending.put("scope", scope);
        return pending;
    }

    private AiDemoModels.NlResponse agentAsk(String text, ViewModels.DatasetView dataset, LocalDate day,
                                             String history, AiRunContext context) {
        return agentAsk(text, dataset, day, history, context, null);
    }

    /**
     * 带路由计划的分析：计划已由 Java 校验，分析 Agent 只能按计划取数与回答。
     * plan=null 时与旧行为完全一致（固定报告入口仍走这条）。
     */
    private AiDemoModels.NlResponse agentAsk(String text, ViewModels.DatasetView dataset, LocalDate day,
                                             String history, AiRunContext context,
                                             com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan plan) {
        com.xiaomi.eagle.platform.ai.AgentAskRequest request =
                new com.xiaomi.eagle.platform.ai.AgentAskRequest();
        request.setText(text);
        request.setDate(day.toString());
        com.xiaomi.eagle.platform.ai.AgentAskRequest.Dataset ds =
                new com.xiaomi.eagle.platform.ai.AgentAskRequest.Dataset();
        ds.setStartDate(dataset.getStartDate() == null ? null : dataset.getStartDate().toString());
        ds.setEndDate(dataset.getEndDate() == null ? null : dataset.getEndDate().toString());
        ds.setDefaultScanDate(dataset.getDefaultScanDate() == null ? null : dataset.getDefaultScanDate().toString());
        request.setDataset(ds);
        request.setProducts(agentProducts());
        request.setCategories(currentCategoryNames());
        request.setInstruction(com.xiaomi.eagle.platform.ai.AgentAskRequest.DEFAULT_INSTRUCTION);
        if (context != null && context.scopeFrom() != null && context.scopeTo() != null) {
            request.setInstruction(request.getInstruction() + "\n本轮已确认查询区间：" + context.scopeFrom()
                    + " 至 " + context.scopeTo() + "，所有统计与原因分析均使用完整区间，不能缩成最后一天。");
        }

        if (StringUtils.hasText(history)) {
            request.setInstruction("上文对话（仅供理解追问，事实必须本轮重新取）：\n" + history);
        }
        com.xiaomi.eagle.platform.ai.AgentAskResponse response = plan == null
                ? platformAiFacade.agentAsk(request, context)
                : platformAiFacade.agentAsk(request, context, plan);
        if (response == null || !StringUtils.hasText(response.getStatus())) {
            return null;
        }
        String status = response.getStatus().trim().toUpperCase(java.util.Locale.ROOT);
        if ("UNSUPPORTED".equals(status)) {
            return unsupported(text, "agent", response.getSuggestedQuestions(), response.getIntent(), day);
        }
        if (!"OK".equals(status) && !"NO_DATA".equals(status)) {
            log.warn("ai.nl.agent status={} error={}", status, response.getError());
            return null;
        }

        Map<String, Object> facts = response.getFacts() == null ? Map.of() : response.getFacts();
        Map<String, Object> metrics = response.getMetrics() == null ? Map.of() : response.getMetrics();
        Set<Double> allowed = new LinkedHashSet<>();
        collectNumbers(facts, allowed);
        collectNumbers(metrics, allowed);
        Set<String> dateTokens = new LinkedHashSet<>();
        collectDates(facts, dateTokens);
        collectDates(metrics, dateTokens);
        String windowStart = StringUtils.hasText(response.getWindowStart())
                ? response.getWindowStart() : day.toString();
        String windowEnd = StringUtils.hasText(response.getWindowEnd())
                ? response.getWindowEnd() : day.toString();
        dateTokens.add(windowStart);
        dateTokens.add(windowEnd);

        String rawConclusion = StringUtils.hasText(response.getConclusion())
                ? response.getConclusion() : response.getHeadline();
        Scrubbed headline = scrub(rawConclusion == null ? "" : rawConclusion, allowed, dateTokens);
        List<String> points = scrubList(response.getPoints(), allowed, dateTokens);
        List<String> evidencePoints = scrubList(response.getEvidence(), allowed, dateTokens);
        List<String> causes = scrubList(response.getCauses(), allowed, dateTokens);
        List<AiDemoModels.AnswerAction> actions = new ArrayList<>();
        for (com.xiaomi.eagle.platform.ai.AnswerActionDto dto
                : response.getActions() == null ? List.<com.xiaomi.eagle.platform.ai.AnswerActionDto>of() : response.getActions()) {
            if (dto == null || !StringUtils.hasText(dto.getText())) {
                continue;
            }
            Scrubbed scrubbed = scrub(dto.getText(), allowed, dateTokens);
            if (!StringUtils.hasText(scrubbed.text)) {
                continue;
            }
            actions.add(fromDto(dto, scrubbed.text));
        }
        // 老版本 agent 只回 headline + points：把 points 当依据，四段仍有内容
        if (evidencePoints.isEmpty()) {
            evidencePoints = new ArrayList<>(points);
        }
        if (!StringUtils.hasText(headline.text) && evidencePoints.isEmpty()) {
            log.warn("ai.nl.agent number check emptied output");
            return null;
        }

        String skuName = response.getSkuName();
        List<AiDemoModels.Quote> quotes = response.getQuotes() == null ? List.of() : response.getQuotes();
        if (StringUtils.hasText(skuName)) {
            // 摘录一律以 Java 取到的当日差评为准：模型转述的原话缺少日期与标签，
            // 而且不允许模型自己编评论，所以这里覆盖 Python 带回的那份。
            MetricQuery quoteQuery = new MetricQuery();
            quoteQuery.setDatasetKey(AiDatasetScope.current());
            quoteQuery.setStartDate(parseOrNull(windowStart) == null ? day : parseOrNull(windowStart));
            quoteQuery.setEndDate(parseOrNull(windowEnd) == null ? day : parseOrNull(windowEnd));
            quoteQuery.setSku(skuName);
            List<AiDemoModels.Quote> fromJava = quotes(quoteQuery);
            if (!fromJava.isEmpty()) {
                quotes = fromJava;
            }
        }
        List<AiDemoModels.Source> sources = response.getSources() == null ? List.of() : response.getSources();
        List<AiDemoModels.ToolCall> toolCalls = new ArrayList<>();
        List<String> sourceLines = new ArrayList<>();
        if (response.getToolCalls() != null) {
            for (com.xiaomi.eagle.platform.ai.AgentAskResponse.ToolCall call : response.getToolCalls()) {
                toolCalls.add(AiDemoModels.ToolCall.builder()
                        .name(call.getName())
                        .arguments(call.getArguments())
                        .ok(call.getOk())
                        .build());
                sourceLines.add(renderToolCall(call.getName(), call.getArguments()));
            }
        }
        String answerText = evidencePoints.isEmpty() ? headline.text : String.join(" ", evidencePoints);
        String intent = agentIntent(response.getIntent(), toolCalls);
        String conclusion = StringUtils.hasText(headline.text) ? headline.text : evidencePoints.get(0);
        String riskLevel = worseRisk(normalizeRisk(response.getRiskLevel()),
                riskLevelOf(num(metrics.get("badRate")), num(metrics.get("psi")), stringFrom(facts, "alertStatus")));
        String queriedCategory = toolCalls.stream()
                .filter(call -> call.getArguments() != null && call.getArguments().get("category") != null)
                .map(call -> String.valueOf(call.getArguments().get("category")))
                .filter(category -> !category.isBlank()).findFirst().orElse(null);
        // 品类工具的证据已经限定范围；旧回显组装器只支持单品/全盘，不能附上全盘图冒充品类图。
        AiDemoModels.EvidenceBlock evidence = queriedCategory != null ? null : evidenceAssembler.build(intent, skuName,
                parseOrNull(windowStart) == null ? day : parseOrNull(windowStart),
                parseOrNull(windowEnd) == null ? day : parseOrNull(windowEnd),
                metrics, quotes, sourceLines);
        // 模型没调 get_action_playbook 时也要有建议（这是规则补齐，不占工具的 3 次预算）；
        // 调过则以规则库清单为白名单，只保留合法 actionId，部门 / 层级 / 优先级以规则库为准。
        ActionPlaybookService.PlaybookResult playbook = playbookFor(
                parseOrNull(windowStart) == null ? day : parseOrNull(windowStart),
                parseOrNull(windowEnd) == null ? day : parseOrNull(windowEnd),
                skuName, queriedCategory, "OK".equals(status) ? "OK" : "NO_DATA", facts);
        String adviceDisclaimer = null;
        // 影响段与 rules 模板同口吻：模型给了就过白名单，没给就留空由 evidence/causes 兼容展示
        String impact = StringUtils.hasText(response.getImpact()) ? response.getImpact() : "";
        if (playbook != null && playbook.hasActions()) {
            actions = pickFromPlaybook(actions, playbook);
            adviceDisclaimer = ActionPlaybookService.ADVICE_DISCLAIMER;
            evidence = attachPlaybook(evidence, playbook);
            causes = mergeCauses(causes, playbook);
        }

        String primaryIntent = plan == null ? intent
                : (plan.primaryType() == null ? intent : plan.primaryType().name());
        return AiDemoModels.NlResponse.builder()
                .intent(primaryIntent)
                .utterance(text)
                .question(text)
                .metrics(metrics)
                .headline(conclusion)
                .conclusion(conclusion)
                .riskLevel(riskLevel)
                .evidencePoints(evidencePoints)
                .causes(causes)
                .impact(impact)
                .actions(actions)
                .evidence(evidence)
                .points(points.isEmpty() ? compatPoints(evidencePoints, causes, actions) : points)
                .answerText(answerText)
                .quotes(quotes)
                .sources(sources)
                .corrected(headline.corrected || Boolean.TRUE.equals(response.getCorrected()))
                .status("OK".equals(status) ? "OK" : "NO_DATA")
                .modelError(response.getError())
                .provider("agent")
                .explanationProvider("agentscope")
                .toolCalls(toolCalls)
                .suggestedQuestions(List.of())
                .disclaimer(QA_DISCLAIMER)
                .adviceDisclaimer(adviceDisclaimer)
                .productId(skuName == null ? null : productIdOf(skuName))
                .skuName(skuName)
                .windowStart(windowStart)
                .windowEnd(windowEnd)
                .alertStatus(stringFrom(facts, "alertStatus"))
                .tagDispersion(boolFrom(facts, "tagDispersion"))
                .taskEvidence(response.getTaskEvidence())
                .generatedAt(LocalDateTime.now())
                .build();
    }

    /**
     * agent 的 intent 是模型自由写的（可能是「商品差评排名」这种中文），
     * 直接塞进 NlResponse 会让前端标签和回显组装器都对不上枚举，这里统一归一到工具口径。
     */
    private String agentIntent(String raw, List<AiDemoModels.ToolCall> calls) {
        if (calls != null) {
            for (AiDemoModels.ToolCall call : calls) {
                String name = call.getName() == null ? "" : call.getName();
                switch (name) {
                    case "get_sku_ranking" -> { return "RANKING"; }
                    case "get_sku_status" -> { return "SKU_STATUS"; }
                    case "get_trend" -> { return "TREND"; }
                    case "get_negative_reasons" -> { return "NEGATIVE_REASON"; }
                    case "get_alerts" -> { return "ALERT_FOLLOW"; }
                    case "get_overview" -> { return "OVERVIEW"; }
                    default -> { }
                }
            }
        }
        if (!StringUtils.hasText(raw)) {
            return "AGENT";
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (List.of("RANKING", "SKU_STATUS", "TREND", "NEGATIVE_REASON", "OVERVIEW", "ALERT_FOLLOW", "AGENT").contains(value)) {
            return value;
        }
        // 兜底按中文关键词判断，顺序与 AiIntentResolver 保持一致
        if (raw.contains("排名") || raw.contains("最严重") || raw.contains("问题商品")) {
            return "RANKING";
        }
        if (raw.contains("单品") || raw.contains("商品状态") || raw.contains("怎么样")) {
            return "SKU_STATUS";
        }
        if (raw.contains("趋势") || raw.contains("走势")) {
            return "TREND";
        }
        if (raw.contains("原因") || raw.contains("差评标签")) {
            return "NEGATIVE_REASON";
        }
        if (raw.contains("预警")) {
            return "ALERT_FOLLOW";
        }
        if (raw.contains("总览") || raw.contains("全盘")) {
            return "OVERVIEW";
        }
        return "AGENT";
    }

    /** 工具轨迹转一行来源文案，例如 get_sku_ranking(date=2026-11-12, metric=badRate)。 */
    private String renderToolCall(String name, Map<String, Object> arguments) {
        if (!StringUtils.hasText(name)) {
            return "";
        }
        if (arguments == null || arguments.isEmpty()) {
            return name + "()";
        }
        String args = arguments.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining(", "));
        return name + "(" + args + ")";
    }

    /** 日期元信息来自当前选择的数据集；不再用官方日期裁掉演示数据范围。 */
    private ViewModels.DatasetView currentDataset(AiDemoModels.AskContext context) {
        String key = context != null && context.getDatasetKey() != null
                ? context.getDatasetKey() : AiDatasetScope.current();
        ViewModels.DatasetView view = key == null ? null : datasetService.currentForDataset(key);
        return view == null ? datasetService.current() : view;
    }

    /** ① 每次问答读取当前品类；② 不把旧美妆样例当成真实目录。 */
    private List<String> currentCategoryNames() {
        return categoryRepository.findAll().stream().map(com.xiaomi.eagle.entity.Category::getName)
                .filter(name -> name != null && !name.isBlank()).distinct().toList();
    }

    /** 商品清单 + 别名：模型只能用这里出现过的名字，避免它自己臆造商品。 */
    private List<com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef> agentProducts() {
        List<com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef> out = new ArrayList<>();
        Map<Long, String> categoryNames = new LinkedHashMap<>();
        for (com.xiaomi.eagle.entity.Category category : categoryRepository.findAll()) {
            categoryNames.put(category.getId(), category.getName());
        }
        for (com.xiaomi.eagle.entity.Product product : productRepository.findAll()) {
            com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef ref =
                    new com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef();
            ref.setProductId(product.getId());
            ref.setSkuName(product.getTitle());
            ref.setExternalSkuId(product.getExternalSkuId());
            ref.setCategory(categoryNames.get(product.getCategoryId()));
            ref.setAliases(new ArrayList<>(AiQueryParser.aliases(product)));
            out.add(ref);
        }
        return out;
    }

    /**
     * 拒答：闲聊或超出能力时不编数字，返回 status=UNSUPPORTED + 3 条固定引导。
     * code 仍为 0，否则前端只能看到一句报错、点不了引导。
     */
    private AiDemoModels.NlResponse unsupported(String text, String provider,
                                                List<String> suggested, String intent, LocalDate day) {
        List<String> tips = suggested == null || suggested.isEmpty()
                ? AiQueryParser.SUGGESTED_QUESTIONS : suggested;
        String headline = "我只能根据已有统计回答商品、差评和预警问题";
        return AiDemoModels.NlResponse.builder()
                .intent(StringUtils.hasText(intent) ? intent : "UNSUPPORTED")
                .utterance(text)
                .question(text)
                .metrics(Map.of())
                .headline(headline)
                .points(List.of())
                .answerText(headline)
                .quotes(List.of())
                .sources(List.of())
                .corrected(false)
                .status("UNSUPPORTED")
                .provider(provider)
                .explanationProvider("template")
                .toolCalls(List.of())
                .suggestedQuestions(tips)
                .disclaimer(QA_DISCLAIMER)
                .windowStart(day == null ? null : day.toString())
                .windowEnd(day == null ? null : day.toString())
                .generatedAt(LocalDateTime.now())
                .build();
    }

    private static String stringFrom(Map<String, Object> facts, String key) {
        Object value = facts == null ? null : facts.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static Boolean boolFrom(Map<String, Object> facts, String key) {
        Object value = facts == null ? null : facts.get(key);
        return value instanceof Boolean b ? b : null;
    }

    // ------------------------------------------------------------------ 事实预计算

    /** 一次取数的结果包：今天 / 对比期 / 各 SKU / 预警 / 优先商品 / 标签 / 原话。 */
    private static final class DailyBundle {
        LocalDate start;
        LocalDate end;
        LocalDate prevStart;
        LocalDate prevEnd;
        ViewModels.Overview today;
        ViewModels.Overview previous;
        List<AiDemoModels.SkuStat> skus = List.of();
        List<AiDemoModels.AlertBrief> alerts = List.of();
        AiDemoModels.SkuStat priority;
        List<ViewModels.FocusPoint> negativeTags = List.of();
        boolean dispersion;
        List<AiDemoModels.Quote> quotes = List.of();
        Map<String, Object> facts = new LinkedHashMap<>();
    }

    private DailyBundle buildFacts(LocalDate start, LocalDate end, LocalDate prevStart, LocalDate prevEnd) {
        DailyBundle b = new DailyBundle();
        b.start = start;
        b.end = end;
        b.prevStart = prevStart;
        b.prevEnd = prevEnd;
        b.today = statisticsService.overview(range(start, end));
        if (prevStart != null && prevEnd != null) {
            b.previous = statisticsService.overview(range(prevStart, prevEnd));
        }
        b.skus = skuStats(start, end);
        b.alerts = alertsCovering(start, end);
        b.priority = pickPriority(b.skus, b.alerts);
        b.negativeTags = negativeTags(b.priority != null ? skuScope(start, end, b.priority.getSku()) : range(start, end), 60);
        b.dispersion = isDispersion(b.negativeTags, b.priority == null ? 0 : nullSafe(b.priority.getBadCount()));
        b.quotes = b.priority != null
                ? quotes(skuScope(start, end, b.priority.getSku()))
                : quotes(range(start, end));

        Map<String, Object> f = b.facts;
        f.put("reportType", start.equals(end) ? "日报" : "区间报告");
        f.put("startDate", start.toString());
        f.put("endDate", end.toString());
        f.put("rangeDays", ChronoUnit.DAYS.between(start, end) + 1);
        f.put("today", metricMap(b.today));
        f.put("previous", b.previous == null ? null : metricMap(b.previous));
        f.put("previousRange", prevStart == null ? null : prevStart + " 至 " + prevEnd);
        f.put("change", changeFacts(b));
        f.put("prioritySku", priorityFacts(b));
        f.put("otherSkus", otherSkuFacts(b));
        f.put("alerts", alertFacts(b.alerts));
        f.put("alertCount", b.alerts.size());
        f.put("dayTags", dayTagFacts(b));
        f.put("quotes", quoteFacts(b.quotes));
        f.put("quoteCount", b.quotes.size());
        f.put("dataNotice", "dayTags 只统计 " + (b.priority == null ? "全盘" : "商品：" + b.priority.getSku())
                + " 在 " + start + " 至 " + end + " 的标签；不得混用其他时间范围或其他商品的数字");
        return b;
    }

    /** 各 SKU 在同一窗口的指标；productId 从商品表解析，不猜。 */
    List<AiDemoModels.SkuStat> skuStats(LocalDate start, LocalDate end) {
        List<ViewModels.RankItem> ranking = statisticsService.skuRanking(range(start, end), 50);
        Map<String, Long> ids = productRepository.findAll().stream()
                .filter(p -> p.getSku() != null)
                .collect(Collectors.toMap(Product::getSku, Product::getId, (a, b2) -> a));
        return ranking.stream()
                .map(r -> AiDemoModels.SkuStat.builder()
                        .productId(ids.get(r.getName()))
                        .sku(r.getName())
                        .total(r.getTotal())
                        .goodCount(r.getGoodCount())
                        .midCount(r.getMidCount())
                        .badCount(r.getBadCount())
                        .psi(r.getPsi())
                        .badRate(r.getBadRate())
                        .priority(false)
                        .build())
                .toList();
    }

    /** 优先商品：达到预警条件且样本达标 > 差评率最高且样本达标 > 差评率最高。 */
    AiDemoModels.SkuStat pickPriority(List<AiDemoModels.SkuStat> skus, List<AiDemoModels.AlertBrief> alerts) {
        if (skus.isEmpty()) {
            return null;
        }
        Set<String> alertTargets = alerts.stream()
                .map(AiDemoModels.AlertBrief::getTargetName)
                .filter(StringUtils::hasText)
                .collect(Collectors.toSet());
        Comparator<AiDemoModels.SkuStat> byBadRate = Comparator
                .comparing((AiDemoModels.SkuStat s) -> s.getBadRate() == null ? -1d : s.getBadRate())
                .thenComparing(s -> s.getBadCount() == null ? 0L : s.getBadCount());

        AiDemoModels.SkuStat picked = skus.stream()
                .filter(s -> alertTargets.contains(s.getSku()) && nullSafe(s.getTotal()) >= MIN_SAMPLE)
                .max(byBadRate)
                .orElse(null);
        if (picked == null) {
            picked = skus.stream()
                    .filter(s -> nullSafe(s.getTotal()) >= MIN_SAMPLE)
                    .max(byBadRate)
                    .orElse(null);
        }
        if (picked == null) {
            picked = skus.stream()
                    .filter(s -> nullSafe(s.getTotal()) > 0)
                    .max(byBadRate)
                    .orElse(skus.get(0));
        }
        picked.setPriority(true);
        return picked;
    }

    /** 负向标签（只保留 negativeCount > 0），按负向条数降序。 */
    List<ViewModels.FocusPoint> negativeTags(MetricQuery query, int limit) {
        return statisticsService.focusPoints(query, Math.max(limit, 200)).stream()
                .peek(AiFactsService::normalizeTagLabel)
                .filter(f -> nullSafe(f.getNegativeCount()) > 0)
                .sorted(Comparator.comparing((ViewModels.FocusPoint f) -> nullSafe(f.getNegativeCount())).reversed()
                        .thenComparing(f -> nullSafe(f.getTotal()), Comparator.reverseOrder()))
                .limit(limit)
                .toList();
    }

    /** 差评点是否分散：负向标签多、且最大单标签条数相对样本很小。 */
    boolean isDispersion(List<ViewModels.FocusPoint> tags, long badCount) {
        if (tags.isEmpty()) {
            return false;
        }
        long top = tags.stream().mapToLong(f -> nullSafe(f.getNegativeCount())).max().orElse(0);
        long threshold = Math.max(3, badCount / 5);
        return tags.size() >= 4 && top <= threshold;
    }

    private AiDemoModels.AlertBrief alertFor(List<AiDemoModels.AlertBrief> alerts, String target) {
        if (!StringUtils.hasText(target)) {
            return null;
        }
        return alerts.stream()
                .filter(a -> target.equals(a.getTargetName()))
                .findFirst()
                .orElseGet(() -> alerts.stream()
                        .filter(a -> a.getTargetName() != null && a.getTargetName().contains(target))
                        .findFirst().orElse(null));
    }

    Long productIdOf(String sku) {
        if (!StringUtils.hasText(sku)) {
            return null;
        }
        return productRepository.findAll().stream()
                .filter(p -> sku.equals(p.getSku()))
                .map(Product::getId)
                .findFirst()
                .orElse(null);
    }

    // ------------------------------------------------------------------ 结论卡

    private AiDemoModels.Priority priorityInsight(DailyBundle b, String title, String body) {
        AiDemoModels.SkuStat p = b.priority;
        AiDemoModels.AlertBrief alert = p == null ? null : alertFor(b.alerts, p.getSku());
        return AiDemoModels.Priority.builder()
                .title(title)
                .body(body)
                .productId(p == null ? null : p.getProductId())
                .productName(p == null ? null : p.getSku())
                .badRate(p == null ? null : p.getBadRate())
                .threshold(alert == null ? null : alert.getThreshold())
                .badCount(p == null ? null : p.getBadCount())
                .totalComments(p == null ? null : p.getTotal())
                .psi(p == null ? null : p.getPsi())
                .alertTriggered(alert != null)
                .alertStatus(alert == null ? null : alert.getStatus())
                .alertName(alert == null ? null : alert.getMetricName())
                .alertWindow(alert == null ? null
                        : alert.getWindowStart() + " 至 " + alert.getWindowEnd())
                .otherSkuSummary(otherSkuSummary(b))
                .build();
    }

    private AiDemoModels.Change changeInsight(DailyBundle b, String title, String body) {
        return AiDemoModels.Change.builder()
                .title(title)
                .body(body)
                .previousDate(comparisonLabel(b))
                .today(metrics(b.today))
                .previous(b.previous == null ? null : metrics(b.previous))
                .hiddenByAverage(hiddenByAverage(b))
                .build();
    }

    private AiDemoModels.Follow followInsight(DailyBundle b, String title, String body) {
        long top = b.negativeTags.stream().mapToLong(f -> nullSafe(f.getNegativeCount())).max().orElse(0);
        return AiDemoModels.Follow.builder()
                .title(title)
                .body(body)
                .tagDispersion(b.dispersion)
                .negativeTagCount(b.negativeTags.size())
                .topNegativeCount(top)
                .build();
    }

    private boolean hiddenByAverage(DailyBundle b) {
        if (b.priority == null || b.today.getBadRate() == null || b.priority.getBadRate() == null) {
            return false;
        }
        return b.priority.getBadRate() >= b.today.getBadRate() + 10;
    }

    private String otherSkuSummary(DailyBundle b) {
        if (b.priority == null) {
            return null;
        }
        List<AiDemoModels.SkuStat> others = b.skus.stream()
                .filter(s -> !s.getSku().equals(b.priority.getSku()))
                .toList();
        if (others.isEmpty()) {
            return "同窗口只有这一个商品，没有对照";
        }
        double min = others.stream().mapToDouble(s -> s.getBadRate() == null ? 0 : s.getBadRate()).min().orElse(0);
        double max = others.stream().mapToDouble(s -> s.getBadRate() == null ? 0 : s.getBadRate()).max().orElse(0);
        if (Math.abs(max - min) < 0.005) {
            return String.format(Locale.ROOT, "其余 %d 个商品差评率均为 %.2f%%", others.size(), max);
        }
        return String.format(Locale.ROOT, "其余 %d 个商品差评率在 %.2f%% 至 %.2f%% 之间", others.size(), min, max);
    }

    private String comparisonLabel(DailyBundle b) {
        if (b.prevStart == null) {
            return null;
        }
        return b.prevStart.equals(b.prevEnd) ? b.prevStart.toString()
                : b.prevStart + " 至 " + b.prevEnd;
    }

    // ------------------------------------------------------------------ facts 片段

    private Map<String, Object> priorityFacts(DailyBundle b) {
        if (b.priority == null) {
            return null;
        }
        AiDemoModels.AlertBrief alert = alertFor(b.alerts, b.priority.getSku());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("productName", b.priority.getSku());
        m.put("productId", b.priority.getProductId());
        m.put("totalComments", b.priority.getTotal());
        m.put("goodCount", b.priority.getGoodCount());
        m.put("midCount", b.priority.getMidCount());
        m.put("badCount", b.priority.getBadCount());
        m.put("badRate", b.priority.getBadRate());
        m.put("psi", b.priority.getPsi());
        m.put("sampleOk", nullSafe(b.priority.getTotal()) >= MIN_SAMPLE);
        m.put("alertTriggered", alert != null);
        if (alert != null) {
            m.put("alertName", alert.getMetricName());
            m.put("alertMetricValue", alert.getMetricValue());
            m.put("alertThreshold", alert.getThreshold());
            m.put("alertStatus", alert.getStatus());
            m.put("alertWindow", alert.getWindowStart() + " 至 " + alert.getWindowEnd());
        }
        m.put("otherSkuSummary", otherSkuSummary(b));
        return m;
    }

    private Map<String, Object> otherSkuFacts(DailyBundle b) {
        if (b.priority == null) {
            return Map.of("count", 0);
        }
        List<AiDemoModels.SkuStat> others = b.skus.stream()
                .filter(s -> !s.getSku().equals(b.priority.getSku()))
                .toList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", others.size());
        m.put("badRateMin", others.stream().mapToDouble(s -> s.getBadRate() == null ? 0 : s.getBadRate()).min().orElse(0));
        m.put("badRateMax", others.stream().mapToDouble(s -> s.getBadRate() == null ? 0 : s.getBadRate()).max().orElse(0));
        m.put("allSame", others.stream().map(AiDemoModels.SkuStat::getBadRate).distinct().count() <= 1);
        m.put("summary", otherSkuSummary(b));
        return m;
    }

    private Map<String, Object> changeFacts(DailyBundle b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("today", metricMap(b.today));
        m.put("previous", b.previous == null ? null : metricMap(b.previous));
        m.put("previousRange", comparisonLabel(b));
        m.put("available", b.previous != null);
        m.put("hiddenByAverage", hiddenByAverage(b));
        if (b.priority != null && b.today.getBadRate() != null) {
            m.put("priorityBadRate", b.priority.getBadRate());
            m.put("allBadRate", b.today.getBadRate());
        }
        return m;
    }

    private Map<String, Object> dayTagFacts(DailyBundle b) {
        Map<String, Object> m = new LinkedHashMap<>();
        long top = b.negativeTags.stream().mapToLong(f -> nullSafe(f.getNegativeCount())).max().orElse(0);
        m.put("scope", b.priority == null ? "全盘" : "商品：" + b.priority.getSku());
        m.put("startDate", b.start.toString());
        m.put("endDate", b.end.toString());
        m.put("negativeTags", focusFacts(b.negativeTags));
        m.put("negativeTagCount", b.negativeTags.size());
        m.put("topNegativeCount", top);
        m.put("tagDispersion", b.dispersion);
        return m;
    }

    // ------------------------------------------------------------------ 取数辅助

    private void requireInDataset(ViewModels.DatasetView dataset, LocalDate day, String label) {
        if (dataset.getStartDate() != null && day.isBefore(dataset.getStartDate())
                || dataset.getEndDate() != null && day.isAfter(dataset.getEndDate())) {
            throw new BusinessException(label + " " + day + " 超出数据集区间 "
                    + dataset.getStartDate() + " 至 " + dataset.getEndDate() + "，不能编造数据");
        }
    }

    Long resolveCategory(String name) {
        return categoryRepository.findAll().stream()
                .filter(c -> name.equals(c.getName()))
                .filter(c -> c.getLevel() == null || c.getLevel() == 1)
                .map(c -> c.getId())
                .findFirst()
                .orElseThrow(() -> new BusinessException("未找到品类「" + name + "」，本次不使用全量数据替代"));
    }

    MetricQuery range(LocalDate start, LocalDate end) {
        MetricQuery q = new MetricQuery();
        q.setDatasetKey(AiDatasetScope.current());
        q.setStartDate(start);
        q.setEndDate(end);
        return q;
    }

    MetricQuery skuScope(LocalDate start, LocalDate end, String sku) {
        MetricQuery q = range(start, end);
        q.setSku(sku);
        return q;
    }

    /** 优先差评，不足时用范围内其他评论补足；总条数不超过 MAX_QUOTES。 */
    List<AiDemoModels.Quote> quotes(MetricQuery base) {
        MetricQuery bad = copy(base);
        bad.setSentiment(-1);
        List<ViewModels.CommentView> records = new ArrayList<>(
                commentService.page(bad, null, 1, 10).getRecords());
        if (records.isEmpty()) {
            records.addAll(commentService.page(copy(base), null, 1, 10).getRecords());
        }
        return pickQuotes(records);
    }

    private List<AiDemoModels.Quote> pickQuotes(List<ViewModels.CommentView> records) {
        List<ViewModels.CommentView> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparing((ViewModels.CommentView c) ->
                c.getSentiment() != null && c.getSentiment() < 0 ? 0 : 1));
        List<AiDemoModels.Quote> list = new ArrayList<>();
        for (ViewModels.CommentView c : ordered) {
            if (list.size() >= MAX_QUOTES) {
                break;
            }
            list.add(AiDemoModels.Quote.builder()
                    .id(c.getId())
                    .productTitle(c.getProductTitle() != null ? c.getProductTitle() : c.getSku())
                    .sentimentLabel(c.getSentimentLabel())
                    .content(c.getContent())
                    // 日期取发布时间的日期部分；标签优先负向，其次第一条。
                    // 前端按「商品 · 日期 · 标签」展示，不再暴露评论 #id。
                    .commentDate(c.getPublishTime() == null ? null : c.getPublishTime().toLocalDate().toString())
                    .tagName(pickTag(c.getTags()))
                    .build());
        }
        return list;
    }

    /** 摘录标签：演示数据里 tags 已是标签名列表，取第一条非空即可，没有就返回 null。 */
    private String pickTag(List<String> tags) {
        if (tags == null) {
            return null;
        }
        for (String tag : tags) {
            if (StringUtils.hasText(tag)) {
                return tag;
            }
        }
        return null;
    }

    List<AiDemoModels.AlertBrief> alertsCovering(LocalDate start, LocalDate end) {
        PageResult<ViewModels.AlertRecordView> page = alertService.records(null, 1, 100);
        return page.getRecords().stream()
                .filter(r -> r.getWindowStart() != null && r.getWindowEnd() != null)
                .filter(r -> !r.getWindowEnd().isBefore(start) && !r.getWindowStart().isAfter(end))
                .map(r -> AiDemoModels.AlertBrief.builder()
                        .id(r.getId())
                        .targetName(r.getTargetName())
                        .metricName(r.getMetricName())
                        .metricValue(r.getMetricValue())
                        .threshold(r.getThreshold())
                        .status(r.getStatus())
                        .windowStart(r.getWindowStart())
                        .windowEnd(r.getWindowEnd())
                        .message(r.getMessage())
                        .build())
                .toList();
    }

    MetricQuery copy(MetricQuery base) {
        MetricQuery q = new MetricQuery();
        q.setDatasetKey(AiDatasetScope.current());
        q.setDatasetKey(base.getDatasetKey());
        q.setPlatform(base.getPlatform());
        q.setCategoryId(base.getCategoryId());
        q.setBrandId(base.getBrandId());
        q.setProductId(base.getProductId());
        q.setSku(base.getSku());
        q.setChannelId(base.getChannelId());
        q.setStartDate(base.getStartDate());
        q.setEndDate(base.getEndDate());
        q.setTagId(base.getTagId());
        q.setKeyword(base.getKeyword());
        return q;
    }

    // ------------------------------------------------------------------ facts 序列化

    private AiDemoModels.Metrics metrics(ViewModels.Overview o) {
        if (o == null) {
            return null;
        }
        return AiDemoModels.Metrics.builder()
                .totalComments(o.getTotalComments())
                .psi(o.getPsi())
                .goodRate(o.getGoodRate())
                .badRate(o.getBadRate())
                .goodCount(o.getGoodCount())
                .midCount(o.getMidCount())
                .badCount(o.getBadCount())
                .build();
    }

    Map<String, Object> metricMap(ViewModels.Overview o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalComments", o.getTotalComments());
        m.put("goodCount", o.getGoodCount());
        m.put("midCount", o.getMidCount());
        m.put("badCount", o.getBadCount());
        m.put("psi", o.getPsi());
        m.put("goodRate", o.getGoodRate());
        m.put("badRate", o.getBadRate());
        return m;
    }

    List<Map<String, Object>> focusFacts(List<ViewModels.FocusPoint> focus) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ViewModels.FocusPoint f : focus) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tagName", f.getTagName());
            m.put("tagPath", f.getTagPath());
            m.put("total", f.getTotal());
            m.put("negativeCount", f.getNegativeCount());
            m.put("negativeRatio", f.getNegativeRatio());
            list.add(m);
        }
        return list;
    }

    List<Map<String, Object>> quoteFacts(List<AiDemoModels.Quote> quotes) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AiDemoModels.Quote q : quotes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", q.getId());
            m.put("productTitle", q.getProductTitle());
            m.put("sentimentLabel", q.getSentimentLabel());
            m.put("content", q.getContent());
            list.add(m);
        }
        return list;
    }

    List<Map<String, Object>> alertFacts(List<AiDemoModels.AlertBrief> alerts) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AiDemoModels.AlertBrief a : alerts) {
            Map<String, Object> m = new LinkedHashMap<>();
            // id / message 供工具接口与面板定位同一条预警，缺失也不影响模型判断。
            m.put("id", a.getId());
            m.put("targetName", a.getTargetName());
            m.put("metricName", a.getMetricName());
            m.put("metricValue", a.getMetricValue());
            m.put("threshold", a.getThreshold());
            m.put("status", a.getStatus());
            m.put("windowStart", a.getWindowStart() == null ? null : a.getWindowStart().toString());
            m.put("windowEnd", a.getWindowEnd() == null ? null : a.getWindowEnd().toString());
            m.put("message", a.getMessage());
            list.add(m);
        }
        return list;
    }

    Map<String, Object> queryMap(LocalDate start, LocalDate end, Object... extra) {
        Map<String, Object> q = new LinkedHashMap<>();
        if (start != null) {
            q.put("startDate", start.toString());
        }
        if (end != null) {
            q.put("endDate", end.toString());
        }
        for (int i = 0; i + 1 < extra.length; i += 2) {
            q.put(String.valueOf(extra[i]), extra[i + 1]);
        }
        return q;
    }

    AiDemoModels.Source source(String api, Map<String, Object> query) {
        return AiDemoModels.Source.builder().api(api).query(query).build();
    }

    private LocalDate maxDate(LocalDate a, LocalDate b) {
        if (b == null) {
            return a;
        }
        return a.isBefore(b) ? b : a;
    }

    private LocalDate minDate(LocalDate a, LocalDate b) {
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? b : a;
    }

    static long nullSafe(Long v) {
        return v == null ? 0L : v;
    }

    // ------------------------------------------------------------------ 模型

    private Map<String, String> parseSections(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        JsonNode node = readJson(raw);
        if (node != null && node.isObject()) {
            node.fields().forEachRemaining(e -> {
                if (e.getValue().isTextual()) {
                    map.put(e.getKey(), e.getValue().asText());
                }
            });
        }
        return map;
    }

    private String answerText(String raw) {
        JsonNode node = readJson(raw);
        if (node != null && node.isObject() && node.path("qaAnswer").isTextual()) {
            return node.path("qaAnswer").asText();
        }
        if (node != null && node.isObject() && node.path("answer").isTextual()) {
            return node.path("answer").asText();
        }
        return raw;
    }

    private JsonNode readJson(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String text = raw.trim();
        if (text.startsWith("```")) {
            int first = text.indexOf('\n');
            int last = text.lastIndexOf("```");
            if (first >= 0 && last > first) {
                text = text.substring(first + 1, last).trim();
            }
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return objectMapper.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 数字校验

    record Scrubbed(String text, boolean corrected) {
    }

    private static final java.util.regex.Pattern SENTENCE =
            java.util.regex.Pattern.compile("[^。！？；\\n]+[。！？；]?");
    private static final java.util.regex.Pattern NUMBER =
            java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final java.util.regex.Pattern[] DATE_SPANS = {
            java.util.regex.Pattern.compile("\\d{4}-\\d{1,2}-\\d{1,2}"),
            java.util.regex.Pattern.compile("\\d{4}\\s*年\\s*\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日?"),
            java.util.regex.Pattern.compile("\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日"),
            java.util.regex.Pattern.compile("\\d{4}-\\d{1,2}")
    };
    private static final java.util.regex.Pattern SHORT_DATE =
            java.util.regex.Pattern.compile("(?<![\\d.])(\\d{1,2})-(\\d{1,2})(?![\\d.])");
    private static final java.util.regex.Pattern ISO_DATE =
            java.util.regex.Pattern.compile("\\d{4}-(\\d{1,2})-(\\d{1,2})");

    /** 把日期片段整体挖掉（含 facts 里出现过的 M-D 简写），避免日期数字被当成统计数字。 */
    private String maskDates(String sentence, Set<String> dateTokens) {
        String masked = sentence;
        for (java.util.regex.Pattern p : DATE_SPANS) {
            masked = p.matcher(masked).replaceAll(" ");
        }
        java.util.regex.Matcher m = SHORT_DATE.matcher(masked);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String token = Integer.parseInt(m.group(1)) + "-" + Integer.parseInt(m.group(2));
            if (dateTokens.contains(token)) {
                m.appendReplacement(sb, " ");
            } else {
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group()));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 收集 facts 里真实出现过的日期（yyyy-MM-dd 及其 M-D 简写）。 */
    private void collectDates(Object node, Set<String> out) {
        if (node == null) {
            return;
        }
        if (node instanceof CharSequence cs) {
            java.util.regex.Matcher m = ISO_DATE.matcher(cs);
            while (m.find()) {
                out.add(Integer.parseInt(m.group(1)) + "-" + Integer.parseInt(m.group(2)));
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            map.values().forEach(v -> collectDates(v, out));
            return;
        }
        if (node instanceof Iterable<?> it) {
            it.forEach(v -> collectDates(v, out));
        }
    }

    /** 逐句校验：句中出现无法对应接口事实的数字，就丢弃该句。 */
    Scrubbed scrub(String text, Set<Double> allowed, Set<String> dateTokens) {
        if (!StringUtils.hasText(text)) {
            return new Scrubbed("", false);
        }
        // 模型偶尔把 JSON 字段名与 true/false 写进正文，这里直接清掉，避免演示时露出实现细节
        text = text.replaceAll("[A-Za-z_.]{3,}\\s*为\\s*(true|false)", "")
                .replaceAll("[，,]{2,}", "，")
                .replaceAll("^[，,。\\s]+", "");
        StringBuilder kept = new StringBuilder();
        boolean corrected = false;
        List<Double> dropped = new ArrayList<>();
        java.util.regex.Matcher m = SENTENCE.matcher(text);
        while (m.find()) {
            String sentence = m.group();
            if (numbersOk(sentence, allowed, dateTokens)) {
                kept.append(sentence);
            } else {
                corrected = true;
                dropped.addAll(offendingNumbers(sentence, allowed, dateTokens));
            }
        }
        String out = kept.toString().trim();
        if (out.isEmpty()) {
            corrected = true;
        }
        if (!dropped.isEmpty()) {
            log.info("ai.verify droppedNumbers={}", dropped);
        }
        return new Scrubbed(out, corrected);
    }

    private List<Double> offendingNumbers(String sentence, Set<Double> allowed, Set<String> dateTokens) {
        List<Double> list = new ArrayList<>();
        String masked = maskDates(sentence, dateTokens);
        java.util.regex.Matcher m = NUMBER.matcher(masked);
        while (m.find()) {
            double value = Double.parseDouble(m.group());
            if (!matchesFact(value, allowed)) {
                list.add(value);
            }
        }
        return list;
    }

    private boolean numbersOk(String sentence, Set<Double> allowed, Set<String> dateTokens) {
        String masked = maskDates(sentence, dateTokens);
        java.util.regex.Matcher m = NUMBER.matcher(masked);
        while (m.find()) {
            double value = Double.parseDouble(m.group());
            if (!matchesFact(value, allowed)) {
                return false;
            }
        }
        return true;
    }

    /** 允许两位小数舍入误差；同时容忍百分比 0-1 / 0-100 两种写法。 */
    private boolean matchesFact(double value, Set<Double> allowed) {
        if (value == 0d) {
            return true;
        }
        for (double candidate : new double[]{value, value * 100, value / 100}) {
            for (double fact : allowed) {
                if (Math.abs(fact - candidate) <= 0.051) {
                    return true;
                }
            }
        }
        return false;
    }

    void collectNumbers(Object node, Set<Double> out) {
        if (node == null) {
            return;
        }
        if (node instanceof Number n) {
            double value = n.doubleValue();
            out.add(value);
            out.add(Math.abs(value));
            return;
        }
        if (node instanceof CharSequence cs) {
            // 工具接口把计数序列化成了字符串（"30"），预警 message 里也混着 "18 / 共 30"。
            // 只要数字出现在工具返回里就算合法，因此这里连文本里的数字一起收集，与原 Python allowed_numbers 同口径。
            java.util.regex.Matcher m = NUMBER.matcher(cs);
            while (m.find()) {
                try {
                    double value = Double.parseDouble(m.group());
                    out.add(value);
                    out.add(Math.abs(value));
                } catch (NumberFormatException ignored) {
                    // 超长数字串无法转 double，直接跳过
                }
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            map.values().forEach(v -> collectNumbers(v, out));
            return;
        }
        if (node instanceof Iterable<?> it) {
            it.forEach(v -> collectNumbers(v, out));
        }
    }
}
