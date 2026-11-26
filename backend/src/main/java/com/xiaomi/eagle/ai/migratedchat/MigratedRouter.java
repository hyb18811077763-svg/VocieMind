package com.xiaomi.eagle.ai.migratedchat;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.AiQueryParser;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Intent;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RouteDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 路由：问题 → 模板 + 槽位 + 缺失项。
 *
 * <p>来源包 {@code RouterService} 的等价实现，但把「模型输出」当成不可信输入：
 * 商品必须在 MVP 商品表里能解析到，品类只认三个官方名，日期跨度有上限。
 * 模型不可用或输出不可解析时退到规则路由——规则路由只认能明确识别的意图，
 * 识别不了就返回 UNKNOWN，让上层走原引擎，而不是硬答。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MigratedRouter {

    private static final int MAX_DAYS = 180;

    private final MigratedChatAgent agent;
    private final MigratedChatPrompts prompts;
    private final MigratedChatProperties properties;
    private final ProductRepository productRepository;

    /**
     * @param history      历史问答文本（可能为空）
     * @param pending      上一轮未完成的草案（可能为空）
     * @param datasetRange 数据集日期区间描述，用于提示词里的可用范围
     */
    public RouteDraft route(String question, String history, MigratedChatModels.PendingDraft pending,
                            String datasetRange, AiRunContext ctx) {
        RouteDraft byModel = routeByModel(question, history, pending, datasetRange, ctx);
        if (byModel != null && byModel.template() != Template.UNKNOWN) {
            return sanitize(byModel, question);
        }
        RouteDraft byRule = routeByRule(question, pending);
        if (byRule != null) {
            return byRule;
        }
        return byModel == null ? RouteDraft.unknown(question) : byModel;
    }

    private RouteDraft routeByModel(String question, String history, MigratedChatModels.PendingDraft pending,
                                    String datasetRange, AiRunContext ctx) {
        if (!agent.ready()) {
            return null;
        }
        String today = java.time.LocalDate.now().toString();
        String prompt = MigratedChatPrompts.ROUTER
                .replace("%TODAY%", today)
                .replace("%DATASET_RANGE%", datasetRange == null ? "未配置" : datasetRange)
                .replace("%HISTORY%", StringUtils.hasText(history) ? history : "无")
                .replace("%PENDING%", pending == null ? "无" : describe(pending))
                .replace("%QUESTION%", question);
        JsonNode node = agent.callJson("eagle-router", prompt, question, ctx, properties.getRouterTimeoutMs());
        if (node == null) {
            return null;
        }
        Template template = parseTemplate(node.path("template").asText(null));
        // 条件任务的模板由问法兜底：模型常把「如果恶化再查原因」答成普通对比，
        // 那样原因工具不会进白名单，条件分支等于不存在。
        if (template != Template.UNKNOWN && conditionalOf(question) && mentionsReason(question)) {
            template = Template.TREND_THEN_REASONS;
        }
        Intent intent = "CLARIFICATION_ANSWER".equalsIgnoreCase(node.path("intent").asText(""))
                ? Intent.CLARIFICATION_ANSWER : Intent.NEW_QUESTION;
        Map<String, Object> slots = new LinkedHashMap<>();
        JsonNode slotsNode = node.path("slots");
        if (slotsNode.isObject()) {
            slotsNode.fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                if (v == null || v.isNull()) {
                    slots.put(e.getKey(), null);
                } else if (v.isNumber()) {
                    slots.put(e.getKey(), v.numberValue());
                } else if (v.isBoolean()) {
                    slots.put(e.getKey(), v.booleanValue());
                } else {
                    slots.put(e.getKey(), v.asText());
                }
            });
        }
        List<String> missing = new ArrayList<>();
        JsonNode missingNode = node.path("missing_slots");
        if (missingNode.isArray()) {
            missingNode.forEach(n -> {
                if (StringUtils.hasText(n.asText())) {
                    missing.add(n.asText().trim());
                }
            });
        }
        String clarify = node.path("clarification_question").asText("");
        double confidence = node.path("confidence").asDouble(0.0);
        return new RouteDraft(intent, template, slots, missing,
                StringUtils.hasText(clarify) ? clarify : null, confidence);
    }

    /**
     * 规则路由：只覆盖三类高置信度问法（评论检索 / 对比 / 标签分布），
     * 其余交给原引擎。注意这里不做「猜商品」以外的补全，避免和模型路由给出两套口径。
     */
    public RouteDraft routeByRule(String question) {
        return routeByRule(question, null);
    }

    public RouteDraft routeByRule(String question, MigratedChatModels.PendingDraft pending) {
        String text = question == null ? "" : question.trim();
        if (text.isEmpty()) {
            return null;
        }
        List<Product> products = productRepository.findAll();
        Product product = AiQueryParser.matchProduct(text, products);
        String category = AiQueryParser.categoryOf(text);
        Map<String, Object> slots = new LinkedHashMap<>();
        if (product != null) {
            slots.put("product", product.getTitle() == null ? product.getSku() : product.getTitle());
        }
        if (category != null) {
            slots.put("category", category);
        }
        Integer days = daysOf(text);
        if (days != null) {
            slots.put("days", days);
        }
        String keyword = keywordOf(text);
        if (keyword != null) {
            slots.put("keyword", keyword);
        }
        boolean compare = text.contains("比前") || text.contains("对比") || text.contains("环比")
                || text.contains("相比");
        // 双交付：「趋势 + 原因」都要看，两个工具按任意顺序调用都属于本轮必交付。
        boolean wantsTrend = text.contains("趋势") || text.contains("走势");
        boolean wantsReason = text.contains("原因") || text.contains("为什么") || text.contains("抱怨")
                || text.contains("质量问题") || text.contains("问题");
        boolean conditional = conditionalOf(text);
        if (compare) {
            // 对比语义要落到槽位上：条件任务也靠它决定是否留第二段窗口。
            slots.put("compare", true);
        }
        Template template;
        if ((wantsTrend && wantsReason) || (wantsReason && conditional)) {
            // 「如果恶化再查原因」即使没提「趋势」，也归到趋势+原因：没有趋势就看不出恶化。
            slots.put("conditional", conditional);
            template = Template.TREND_THEN_REASONS;
        } else if (compare) {
            slots.put("compare", true);
            template = Template.COMPARISON;
        } else if (text.contains("为什么") || text.contains("原因")) {
            template = Template.TAG_BREAKDOWN;
        } else if (text.contains("趋势") || text.contains("走势") || text.contains("涨")
                || text.contains("降") || text.contains("变化")) {
            template = Template.SINGLE_TREND;
        } else if (keyword != null && (text.contains("几条") || text.contains("原话")
                || text.contains("评论") || text.contains("吐槽"))) {
            template = Template.COMMENT_LIST;
        } else if (text.contains("排行") || text.contains("哪个") || text.contains("最差")) {
            template = Template.PRODUCT_RANKING;
        } else if (product != null || category != null) {
            template = Template.STAT_SUMMARY;
        } else {
            return null;
        }
        Intent intent = Intent.NEW_QUESTION;
        // 上一轮问了商品、这一轮只回「精华A」：按补参处理，沿用上一轮模板。
        if (pending != null && text.length() <= 12 && (product != null || category != null)
                && !text.contains("为什么") && !text.contains("趋势")) {
            intent = Intent.CLARIFICATION_ANSWER;
            if (pending.draft() != null && pending.draft().template() != null
                    && pending.draft().template() != Template.UNKNOWN) {
                template = pending.draft().template();
            }
        }
        return new RouteDraft(intent, template, slots, List.of(), null, 0.55);
    }

    /** 模型的槽位要在进入计划前清洗：商品必须能解析，否则记为缺失。 */
    private RouteDraft sanitize(RouteDraft draft, String question) {
        Map<String, Object> slots = new LinkedHashMap<>(draft.slots());
        List<String> missing = new ArrayList<>(draft.missingSlots() == null ? List.of() : draft.missingSlots());
        Object product = slots.get("product");
        if (product != null && StringUtils.hasText(String.valueOf(product))) {
            Product matched = AiQueryParser.matchProduct(String.valueOf(product), productRepository.findAll());
            if (matched != null) {
                slots.put("product", matched.getTitle() == null ? matched.getSku() : matched.getTitle());
            } else {
                slots.remove("product");
                if (!missing.contains("product")) {
                    missing.add("product");
                }
            }
        }
        Object category = slots.get("category");
        if (category != null && StringUtils.hasText(String.valueOf(category))) {
            String normalized = AiQueryParser.requireCategory(category);
            if (normalized == null) {
                slots.remove("category");
            } else {
                slots.put("category", normalized);
            }
        }
        Object days = slots.get("days");
        if (days instanceof Number n && n.intValue() > MAX_DAYS) {
            slots.put("days", MAX_DAYS);
        }
        if (draft.template() == Template.TREND_THEN_REASONS) {
            // 条件语义以用户原话为准：模型漏填 conditional 时按句式兜底。
            Object flag = slots.get("conditional");
            slots.put("conditional", Boolean.TRUE.equals(flag) || conditionalOf(question));
        }
        String clarify = draft.clarificationQuestion();
        if (!missing.isEmpty() && !StringUtils.hasText(clarify)) {
            clarify = "请补充：" + String.join("、", missing);
        }
        return new RouteDraft(draft.intent(), draft.template(), slots, missing, clarify, draft.confidence());
    }

    /** 「如果恶化，再查原因」这类条件句式；「趋势和原因都要」不算条件。 */
    /** 问法里点名要原因/问题：条件任务必须包含原因这一交付。 */
    private boolean mentionsReason(String question) {
        String text = question == null ? "" : question;
        return text.contains("原因") || text.contains("为什么") || text.contains("问题")
                || text.contains("抱怨") || text.contains("归因");
    }

    public boolean conditionalOf(String question) {
        String text = question == null ? "" : question;
        if (text.isEmpty()) {
            return false;
        }
        boolean hasIf = text.contains("如果") || text.contains("若") || text.contains("要是")
                || text.contains("万一") || text.contains("假如");
        boolean hasThen = text.contains("再") || text.contains("才") || text.contains("的话");
        return hasIf && hasThen;
    }

    private Template parseTemplate(String raw) {
        if (!StringUtils.hasText(raw)) {
            return Template.UNKNOWN;
        }
        String v = raw.trim().toUpperCase(Locale.ROOT);
        for (Template t : Template.values()) {
            if (t.name().equals(v)) {
                return t;
            }
        }
        return Template.UNKNOWN;
    }

    private String describe(MigratedChatModels.PendingDraft pending) {
        if (pending == null || pending.draft() == null) {
            return "无";
        }
        return "原问题：" + pending.originalQuestion()
                + "；模板：" + pending.draft().template()
                + "；已有槽位：" + pending.draft().slots()
                + "；仍缺：" + pending.draft().missingSlots();
    }

    /** 「最近7天」「近 30 天」「前7天」里的天数；没有明确跨度返回 null。 */
    public Integer daysOf(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:最近|近|前|过去|这)\\s*(\\d{1,3})\\s*天").matcher(text);
        if (m.find()) {
            int days = Integer.parseInt(m.group(1));
            return days <= 0 ? null : Math.min(days, MAX_DAYS);
        }
        // 中文数字兜底：七天/十四天
        java.util.regex.Matcher zh = java.util.regex.Pattern
                .compile("(?:最近|近|前|过去)\\s*([一二三四五六七八九十]{1,3})\\s*天").matcher(text);
        if (zh.find()) {
            int days = chineseNumber(zh.group(1));
            return days <= 0 ? null : Math.min(days, MAX_DAYS);
        }
        return null;
    }

    private int chineseNumber(String raw) {
        String digits = "零一二三四五六七八九";
        if (raw.length() == 1) {
            return Math.max(0, digits.indexOf(raw.charAt(0)));
        }
        if (raw.startsWith("十")) {
            return 10 + Math.max(0, digits.indexOf(raw.charAt(1)));
        }
        if (raw.contains("十")) {
            int idx = raw.indexOf('十');
            int tens = Math.max(0, digits.indexOf(raw.charAt(0)));
            int ones = idx + 1 < raw.length() ? Math.max(0, digits.indexOf(raw.charAt(idx + 1))) : 0;
            return tens * 10 + ones;
        }
        return 0;
    }

    /** 只提取明确的评论关键词，不做同义词扩展：扩出来的词查不到就会被当成「没数据」。 */
    public String keywordOf(String text) {
        for (String word : List.of("包装", "刺鼻", "过敏", "搓泥", "假滑", "闷痘", "掉色", "卡粉",
                "色差", "干燥", "油腻", "香味", "物流", "客服", "漏液", "贵")) {
            if (text.contains(word)) {
                return word;
            }
        }
        return null;
    }
}
