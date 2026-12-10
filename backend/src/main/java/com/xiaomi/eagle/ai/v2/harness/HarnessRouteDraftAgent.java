package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.AiQueryParser;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AiV2Models.RouteProposal;
import com.xiaomi.eagle.ai.v2.AiV2Models.RouteProposal.Action;
import com.xiaomi.eagle.ai.v2.AiV2Router;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.query.QueryContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原生 {@code HarnessAgent} 阶段一（规划阶段）：理解用户问题与多轮补参上下文，直接产出结构化 {@link RouteProposal} 草案。
 *
 * <p>核心安全边界：
 * <ul>
 *   <li>通过 {@link HarnessRuntimeFactory#callStage1Draft} 启动禁用全部工具与子 Agent 能力的受限 {@code HarnessAgent}；</li>
 *   <li>叠加 {@link G3AgentScopeMiddleware#forStage1Draft}，强制阶段一业务工具调用与子 Agent 启动次数恒为 0；</li>
 *   <li>结构化完备入口直接旁路模型（0 模型调用），模型不可用或超预算时平稳回退至确定性规则解析；</li>
 *   <li>阶段一仅输出待审批草案，交由 G2（{@link RouteScopeGate}）校验范围后签发不可变 {@link RoutePlan}。</li>
 * </ul>
 */
@Slf4j
@Component
public class HarnessRouteDraftAgent implements AiV2Router {

    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern DAYS_PATTERN = Pattern.compile("(?:最近|近|过去|前)\\s*(\\d{1,3})\\s*天");
    private static final Set<String> VALID_TASKS = Set.of(
            "OVERVIEW", "TREND", "NEGATIVE_REASON", "COMPARISON",
            "RANKING", "COMMENT_LIST", "TREND_THEN_REASONS", "ALERT_FOLLOW");

    private static final String STAGE1_DRAFT_PROMPT = """
            你是小米 VoiceMind 客户之声主控智能体（HarnessAgent）的阶段一规划器。
            你只负责理解用户意图、多轮补参动作与候选范围槽位，禁止调用任何工具、禁止启动子 Agent、禁止编造统计数字。
            今天日期：%TODAY%（Asia/Shanghai）。
            当前待补参草案：%PENDING%
            最近会话上下文：%HISTORY%

            请严格输出一个合法 JSON 对象（不要加 ```json 围栏或多余说明）：
            {
              "action": "NEW_QUESTION | SUPPLEMENT | CANCEL | AMBIGUOUS",
              "task": "OVERVIEW | TREND | NEGATIVE_REASON | COMPARISON | RANKING | COMMENT_LIST | TREND_THEN_REASONS | ALERT_FOLLOW",
              "conditional": true/false,
              "candidateSku": "字符串或 null",
              "candidateCategory": "护肤精华 | 粉底液 | 口红 | null",
              "candidateKeyword": "字符串或 null",
              "startDate": "yyyy-MM-dd 或 null",
              "endDate": "yyyy-MM-dd 或 null",
              "days": 整数或 null,
              "missingFields": [],
              "clarificationQuestion": "字符串或 null"
            }

            规划规则：
            1. 若问句含条件归因（如“最近7天负面趋势，如果明显上涨再查原因”），task 必须为 TREND_THEN_REASONS 且 conditional=true。
            2. 若存在待补参草案且用户仅补充商品/日期/品类，action=SUPPLEMENT；若明确说取消/算了，action=CANCEL；若提出新问题，action=NEW_QUESTION。
            """;

    private final HarnessRuntimeFactory runtimeFactory;
    private final long routerTimeoutMs;

    /** 确定性 T1 快路径开关：默认开启；异常时关闭回到阶段一模型/规则。 */
    @Value("${eagle.ai.v2.t1-fast-path-enabled:true}")
    private boolean t1FastPathEnabled = true;

    @Autowired
    public HarnessRouteDraftAgent(HarnessRuntimeFactory runtimeFactory,
                                  @Value("${eagle.ai.v2.router-timeout-ms:5000}") long routerTimeoutMs) {
        this.runtimeFactory = runtimeFactory;
        this.routerTimeoutMs = Math.max(500L, routerTimeoutMs);
    }

    @Override
    public RouteProposal route(String question,
                               String history,
                               AiV2Models.RouteIntent baseIntent,
                               AiV2Models.ClarificationDraft pendingDraft,
                               AiRunContext context,
                               AiExecutionState state) {
        int toolsBefore = context == null ? 0 : context.toolCalls();
        int delegationsBefore = state == null ? 0 : state.delegations().size();
        String text = question == null ? "" : question.trim();

        // ① 确定性 T1 快路径：显式 SKU + 锁定日期 + 明确指标问题，0 模型调用直接生成 OVERVIEW 草案。
        //    只有 Java 能确定解析时才旁路；多候选、需要推理或缺参仍走阶段一模型/规则。
        RouteProposal raw;
        if (t1FastPathEnabled && isT1FastPath(baseIntent, pendingDraft, text)) {
            raw = new RouteProposal(Action.NEW_QUESTION, "OVERVIEW", false,
                    baseIntent.sku(), baseIntent.category(), null,
                    baseIntent.startDate(), baseIntent.endDate(), null,
                    List.of(), null, "HARNESS_DRAFT_T1_FAST");
        } else if (isStructuredBypass(baseIntent, pendingDraft)) {
            raw = new RouteProposal(Action.NEW_QUESTION, baseIntent.task(), baseIntent.conditional(),
                    baseIntent.sku(), baseIntent.category(), null,
                    baseIntent.startDate(), baseIntent.endDate(), null,
                    List.of(), null, "HARNESS_DRAFT_STRUCTURED");
        } else if (pendingDraft != null && isCancelUtterance(text)) {
            // ② 待补参状态下命中显式取消词：确定性返回 CANCEL，不浪费模型预算。
            raw = new RouteProposal(Action.CANCEL,
                    pendingDraft.intent() == null ? "OVERVIEW" : pendingDraft.intent().task(),
                    false, null, null, null, null, null, null, List.of(), null, "HARNESS_DRAFT_RULE");
        } else {
            // ③ 启动原生 HarnessAgent 阶段一单轮草案规划；若模型未配置、关闭或超时则回退确定性规则解析。
            RouteProposal modelProposal = null;
            if (runtimeFactory != null && runtimeFactory.modelReady(context) && canInvokeModel(context, state)) {
                modelProposal = draftByHarnessStage1(text, history, pendingDraft, context, state);
            }
            raw = modelProposal != null ? modelProposal : draftByRule(text, baseIntent, pendingDraft);
        }

        // ④ 强断言阶段一零工具调用、零专家委托，防止规划阶段越界产生任何业务副作用。
        if (context != null && context.toolCalls() != toolsBefore) {
            throw new IllegalStateException("Harness 阶段一禁止调用业务工具 toolCallsBefore="
                    + toolsBefore + " after=" + context.toolCalls());
        }
        if (state != null && state.delegations().size() != delegationsBefore) {
            throw new IllegalStateException("Harness 阶段一禁止启动子 Agent 委托 delegationsBefore="
                    + delegationsBefore + " after=" + state.delegations().size());
        }
        return raw;
    }

    private RouteProposal draftByHarnessStage1(String question,
                                               String history,
                                               AiV2Models.ClarificationDraft pendingDraft,
                                               AiRunContext context,
                                               AiExecutionState state) {
        String today = LocalDate.now(QueryContext.ZONE).toString();
        String prompt = STAGE1_DRAFT_PROMPT
                .replace("%TODAY%", today)
                .replace("%PENDING%", describePending(pendingDraft))
                .replace("%HISTORY%", history == null || history.isBlank() ? "无" : history.trim());
        JsonNode node = runtimeFactory.callStage1Draft(prompt, question, context, state, routerTimeoutMs);
        if (node == null || !node.isObject()) {
            return null;
        }
        Action action = parseAction(textOrNull(node, "action"), pendingDraft, question);
        String task = normalizeTask(textOrNull(node, "task"), question);
        boolean conditional = node.path("conditional").asBoolean(false) || isConditionalQuestion(question);
        if (RoutePlanPlanner.isReportIntent(question)) {
            task = "OVERVIEW";
            conditional = false;
        } else if (conditional && mentionsReason(question)) {
            task = "TREND_THEN_REASONS";
        }
        String candidateSku = textOrNull(node, "candidateSku");
        String candidateCategory = AiQueryParser.requireCategory(textOrNull(node, "candidateCategory"));
        String candidateKeyword = textOrNull(node, "candidateKeyword");
        LocalDate startDate = parseDate(textOrNull(node, "startDate"));
        LocalDate endDate = parseDate(textOrNull(node, "endDate"));
        Integer days = node.path("days").isInt() ? Integer.valueOf(node.path("days").asInt()) : parseDays(question);
        List<String> missing = new ArrayList<>();
        JsonNode missingNode = node.path("missingFields");
        if (missingNode.isArray()) {
            missingNode.forEach(item -> {
                String value = item == null ? "" : item.asText("").trim();
                if (!value.isBlank()) {
                    missing.add(value);
                }
            });
        }
        String clarify = textOrNull(node, "clarificationQuestion");
        return new RouteProposal(action, task, conditional, candidateSku, candidateCategory,
                candidateKeyword, startDate, endDate, days, missing, clarify, "HARNESS_DRAFT_LLM");
    }

    public RouteProposal draftByRule(String question,
                                     AiV2Models.RouteIntent baseIntent,
                                     AiV2Models.ClarificationDraft pendingDraft) {
        boolean conditional = isConditionalQuestion(question);
        String task = inferTask(question, baseIntent);
        if (RoutePlanPlanner.isReportIntent(question)) {
            task = "OVERVIEW";
            conditional = false;
        } else if (conditional && mentionsReason(question)) {
            task = "TREND_THEN_REASONS";
        }
        String category = AiQueryParser.categoryOf(question);
        Integer days = parseDays(question);
        LocalDate[] isoDates = extractTwoDates(question);

        Action action = Action.NEW_QUESTION;
        String candidateSku = null;
        if (pendingDraft != null) {
            String candidateHit = RouteScopeGate.candidateIn(question, pendingDraft.candidates());
            if (candidateHit != null) {
                action = Action.SUPPLEMENT;
                candidateSku = candidateHit;
            } else if (looksLikePureSupplement(question, days, isoDates, category)) {
                action = Action.SUPPLEMENT;
            }
            if (action == Action.SUPPLEMENT && pendingDraft.intent() != null) {
                task = pendingDraft.intent().task();
                conditional = pendingDraft.intent().conditional() || conditional;
            }
        }
        return new RouteProposal(action, task, conditional, candidateSku, category, null,
                isoDates[0], isoDates[1], days, List.of(), null, "HARNESS_DRAFT_RULE");
    }

    /**
     * 确定性 T1 快路径：商品、日期区间、数据集已锁定，问题只问明确指标，不含分析/归因/证据诉求。
     * 满足时跳过阶段一模型，T1 的模型调用为 0。
     */
    private boolean isT1FastPath(AiV2Models.RouteIntent baseIntent,
                                 AiV2Models.ClarificationDraft pendingDraft, String question) {
        if (pendingDraft != null || baseIntent == null || question == null || question.isBlank()) {
            return false;
        }
        if (baseIntent.sku() == null || baseIntent.sku().isBlank()
                || baseIntent.startDate() == null || baseIntent.endDate() == null
                || !baseIntent.rangeLocked()
                || baseIntent.datasetKey() == null || baseIntent.datasetKey().isBlank()) {
            return false;
        }
        String task = baseIntent.task();
        if (task != null && !"OVERVIEW".equalsIgnoreCase(task)) {
            return false;
        }
        String q = question.trim();
        boolean metricQuestion = q.contains("差评率") || q.contains("好评率") || q.contains("负面率")
                || q.contains("评论量") || q.contains("多少条") || q.contains("情感指数")
                || q.contains("占比") || q.contains("总数") || q.contains("几条");
        boolean analysis = q.contains("原因") || q.contains("为什么") || q.contains("为何")
                || q.contains("原话") || q.contains("诉求") || q.contains("对比")
                || q.contains("趋势") || q.contains("上涨") || q.contains("下降")
                || q.contains("风险") || q.contains("异常") || q.contains("建议")
                || q.contains("排行") || q.contains("巡检") || q.contains("证据");
        return metricQuestion && !analysis;
    }

    private boolean isStructuredBypass(AiV2Models.RouteIntent baseIntent,
                                       AiV2Models.ClarificationDraft pendingDraft) {
        if (pendingDraft != null || baseIntent == null) {
            return false;
        }
        return baseIntent.sku() != null && !baseIntent.sku().isBlank()
                && baseIntent.rangeLocked()
                && baseIntent.task() != null
                && !"OVERVIEW".equalsIgnoreCase(baseIntent.task());
    }

    private boolean canInvokeModel(AiRunContext context, AiExecutionState state) {
        if (context == null || (state != null && !state.usable())) {
            return false;
        }
        boolean agentEnabled = context.runtime() == null || context.runtime().agentEnabled();
        return agentEnabled
                && !context.cancelled()
                && context.modelRemainingMillis() > 0
                && context.requestRemainingMillis() > 0
                && context.modelCalls() < context.maxModelCalls();
    }

    private Action parseAction(String raw, AiV2Models.ClarificationDraft pendingDraft, String question) {
        if (pendingDraft == null) {
            if ("AMBIGUOUS".equalsIgnoreCase(raw)) {
                return Action.AMBIGUOUS;
            }
            return Action.NEW_QUESTION;
        }
        if (raw == null) {
            return isCancelUtterance(question) ? Action.CANCEL : Action.NEW_QUESTION;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "SUPPLEMENT" -> Action.SUPPLEMENT;
            case "CANCEL" -> Action.CANCEL;
            case "AMBIGUOUS" -> Action.AMBIGUOUS;
            default -> Action.NEW_QUESTION;
        };
    }

    private String normalizeTask(String rawTask, String question) {
        if (rawTask != null) {
            String upper = rawTask.trim().toUpperCase(Locale.ROOT);
            if (VALID_TASKS.contains(upper)) {
                return upper;
            }
        }
        return inferTask(question, null);
    }

    private String inferTask(String question, AiV2Models.RouteIntent baseIntent) {
        String text = question == null ? "" : question;
        boolean wantsTrend = text.contains("趋势") || text.contains("走势") || text.contains("上涨")
                || text.contains("下降") || text.contains("波动");
        boolean wantsReason = mentionsReason(text);
        if (wantsTrend && (wantsReason || isConditionalQuestion(text))) {
            return "TREND_THEN_REASONS";
        }
        if (text.contains("预警") || text.contains("告警")) {
            return "ALERT_FOLLOW";
        }
        if (text.contains("对比") || text.contains("环比") || text.contains("同比") || text.contains("相比")) {
            return "COMPARISON";
        }
        if (wantsReason) {
            return "NEGATIVE_REASON";
        }
        if (wantsTrend) {
            return "TREND";
        }
        if (text.contains("排行") || text.contains("排名") || text.contains("最差")) {
            return "RANKING";
        }
        if (text.contains("原话") || text.contains("几条") || text.contains("评论列表")) {
            return "COMMENT_LIST";
        }
        if (baseIntent != null && baseIntent.task() != null && !baseIntent.task().isBlank()) {
            return baseIntent.task();
        }
        return "OVERVIEW";
    }

    private boolean isConditionalQuestion(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        boolean hasIf = text.contains("如果") || text.contains("若") || text.contains("要是")
                || text.contains("假如") || text.contains("明显上涨") || text.contains("明显恶化");
        boolean hasThen = text.contains("再") || text.contains("才") || text.contains("的话");
        return hasIf && hasThen;
    }

    private boolean mentionsReason(String text) {
        if (text == null) {
            return false;
        }
        return text.contains("原因") || text.contains("为什么") || text.contains("质量问题")
                || text.contains("抱怨") || text.contains("标签") || text.contains("问题");
    }

    private boolean isCancelUtterance(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.trim().toLowerCase(Locale.ROOT);
        return lower.equals("取消") || lower.equals("算了") || lower.equals("不查了")
                || lower.equals("不用了") || lower.equals("cancel") || lower.contains("取消本次");
    }

    private boolean looksLikePureSupplement(String question, Integer days, LocalDate[] dates, String category) {
        if (question == null || question.isBlank() || question.length() > 24) {
            return false;
        }
        return days != null || dates[0] != null || category != null;
    }

    private Integer parseDays(String question) {
        if (question == null) {
            return null;
        }
        Matcher m = DAYS_PATTERN.matcher(question);
        if (m.find()) {
            try {
                int val = Integer.parseInt(m.group(1));
                return val > 0 ? Math.min(val, 180) : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private LocalDate[] extractTwoDates(String question) {
        if (question == null) {
            return new LocalDate[]{null, null};
        }
        Matcher m = ISO_DATE.matcher(question);
        List<LocalDate> found = new ArrayList<>();
        while (m.find() && found.size() < 2) {
            LocalDate d = parseDate(m.group(1));
            if (d != null) {
                found.add(d);
            }
        }
        if (found.size() == 2) {
            return found.get(0).isAfter(found.get(1))
                    ? new LocalDate[]{found.get(1), found.get(0)}
                    : new LocalDate[]{found.get(0), found.get(1)};
        }
        if (found.size() == 1) {
            return new LocalDate[]{found.get(0), found.get(0)};
        }
        return new LocalDate[]{null, null};
    }

    private LocalDate parseDate(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(text.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode child = node.path(field);
        if (child.isMissingNode() || child.isNull()) {
            return null;
        }
        String text = child.asText("").trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text) ? null : text;
    }

    private String describePending(AiV2Models.ClarificationDraft draft) {
        if (draft == null) {
            return "无";
        }
        return "draftId=" + draft.draftId()
                + ", version=" + draft.version()
                + ", 原问题=" + draft.question()
                + ", 缺失=" + draft.missingFields()
                + ", 候选=" + draft.candidates()
                + ", 已追问次数=" + draft.followUps();
    }

    private String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
