package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.AiQueryParser;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AiV2Models.RouteProposal;
import com.xiaomi.eagle.ai.v2.AiV2Models.RouteProposal.Action;
import com.xiaomi.eagle.ai.v2.AiV2Router;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.query.QueryContext;
import lombok.extern.slf4j.Slf4j;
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
 * V2 阶段 I 路由智能体：在 G2 审批之前运行，产出不可信的 {@link RouteProposal}。
 *
 * <p>关键边界：
 * <ul>
 *   <li>绝不查询 ES、绝不授予数据集权限；</li>
 *   <li>结构化入口（已显式指定 SKU、锁定日期范围、非默认 OVERVIEW 任务且无待补参草案）直接旁路模型（0 模型调用）；</li>
 *   <li>复用 {@link MigratedChatAgent}（内部已通过 {@code GatedChatModel} 扣减同一请求的 {@code modelCalls}）；</li>
 *   <li>存在待补参草案时识别 {@code SUPPLEMENT / NEW_QUESTION / CANCEL / AMBIGUOUS}；</li>
 *   <li>模型不可用、超时或输出非法 JSON 时，平稳回退到确定性规则路由。</li>
 * </ul>
 */
@Slf4j
@Component
public class V2RouterAgent implements AiV2Router {

    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern DAYS_PATTERN = Pattern.compile("(?:最近|近|过去|前)\\s*(\\d{1,3})\\s*天");
    private static final Set<String> VALID_TASKS = Set.of(
            "OVERVIEW", "TREND", "NEGATIVE_REASON", "COMPARISON",
            "RANKING", "COMMENT_LIST", "TREND_THEN_REASONS", "ALERT_FOLLOW");

    private static final String ROUTER_PROMPT = """
            你是小米 VoiceMind 客户之声系统的路由智能体。你只负责识别用户意图、补参动作与候选槽位，不查询数据库、不编造数字。
            今天日期：%TODAY%（Asia/Shanghai）。
            当前待补参草案：%PENDING%
            最近历史上下文：%HISTORY%

            请严格输出一个合法 JSON 对象（不要加 ```json 围栏或多余解释）：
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

            规则：
            1. 如果用户问句类似「最近7天负面趋势，如果明显上涨再查质量问题」，task 必须为 TREND_THEN_REASONS 且 conditional=true。
            2. 如果存在待补参草案，且用户只补充商品/日期/范围，action=SUPPLEMENT；如果明确放弃或说取消/算了，action=CANCEL；如果提出全新问题，action=NEW_QUESTION。
            """;

    private final MigratedChatAgent agent;
    private final long routerTimeoutMs;

    @org.springframework.beans.factory.annotation.Autowired
    public V2RouterAgent(MigratedChatAgent agent,
                         @Value("${eagle.ai.v2.router-timeout-ms:4000}") long routerTimeoutMs) {
        this.agent = agent;
        this.routerTimeoutMs = Math.max(500L, routerTimeoutMs);
    }

    @Override
    public RouteProposal route(String question, String history, AiV2Models.RouteIntent baseIntent,
                               AiV2Models.ClarificationDraft pendingDraft,
                               AiRunContext context, AiExecutionState state) {
        String text = question == null ? "" : question.trim();

        // 1. 结构化入口旁路：已带完整任务、商品与锁定日期且不在补参状态，无需消耗路由模型。
        if (isStructuredBypass(baseIntent, pendingDraft)) {
            return new RouteProposal(Action.NEW_QUESTION, baseIntent.task(), baseIntent.conditional(),
                    baseIntent.sku(), baseIntent.category(), null,
                    baseIntent.startDate(), baseIntent.endDate(), null,
                    List.of(), null, "STRUCTURED");
        }

        // 2. 显式取消词在待补参状态下直接判定 CANCEL（确定性且不浪费预算）。
        if (pendingDraft != null && isCancelUtterance(text)) {
            return new RouteProposal(Action.CANCEL, pendingDraft.intent() == null ? "OVERVIEW" : pendingDraft.intent().task(),
                    false, null, null, null, null, null, null, List.of(), null, "RULE");
        }

        // 3. LLM 路由（与分析阶段共享同一 AiRunContext 模型预算，不重复记数）。
        if (agent != null && agent.ready() && canInvokeModel(context, state)) {
            RouteProposal llm = routeByModel(text, history, pendingDraft, context);
            if (llm != null) {
                return llm;
            }
        }

        // 4. 确定性规则兜底。
        return routeByRule(text, baseIntent, pendingDraft);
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
        return !context.cancelled()
                && context.modelRemainingMillis() > 0
                && context.requestRemainingMillis() > 0
                && context.modelCalls() < context.maxModelCalls();
    }

    private RouteProposal routeByModel(String question, String history,
                                       AiV2Models.ClarificationDraft pendingDraft,
                                       AiRunContext context) {
        String today = LocalDate.now(QueryContext.ZONE).toString();
        String prompt = ROUTER_PROMPT
                .replace("%TODAY%", today)
                .replace("%PENDING%", describePending(pendingDraft))
                .replace("%HISTORY%", history == null || history.isBlank() ? "无" : clip(history, 1200));
        JsonNode node = agent.callJson("eagle-v2-router", prompt, question, context, routerTimeoutMs);
        if (node == null || !node.isObject()) {
            return null;
        }
        Action action = parseAction(textOrNull(node, "action"), pendingDraft, question);
        String rawTask = textOrNull(node, "task");
        String task = normalizeTask(rawTask, question);
        boolean conditional = node.path("conditional").asBoolean(false) || isConditionalQuestion(question);
        if (com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner.isReportIntent(question)) {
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
                candidateKeyword, startDate, endDate, days, missing, clarify, "LLM");
    }

    RouteProposal routeByRule(String question, AiV2Models.RouteIntent baseIntent,
                              AiV2Models.ClarificationDraft pendingDraft) {
        boolean conditional = isConditionalQuestion(question);
        String task = inferTask(question, baseIntent);
        if (conditional && mentionsReason(question)) {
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
                isoDates[0], isoDates[1], days, List.of(), null, "RULE");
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
