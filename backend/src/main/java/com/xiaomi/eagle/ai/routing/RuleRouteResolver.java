package com.xiaomi.eagle.ai.routing;

import com.xiaomi.eagle.ai.routing.RouteModels.Decision;
import com.xiaomi.eagle.ai.routing.RouteModels.ProductRef;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteDraft;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteInput;
import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteSource;
import com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import com.xiaomi.eagle.ai.routing.RouteModels.TimeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TimeSpec;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则路由：模型关闭 / 无 key / 路由超时 / 输出非法时的确定性兜底。
 *
 * <p>只处理「句子里真的说清楚了」的需求：命中关键词的任务按出现顺序最多三个，
 * 对象从目录里找，日期只认 ISO 日期与固定相对说法。说不清就交给校验器返回澄清，
 * 绝不为了"有个结果"硬猜一个意图——那正是旧链路静默漏任务的根源。
 *
 * <p>规则草稿同样要过 {@link RoutePlanValidator}：规则不是特权通道，
 * 商品/日期/越界语义的校验必须与模型路径完全一致。
 */
@Component
@RequiredArgsConstructor
public class RuleRouteResolver {

    private final RoutePlanValidator validator;

    /** 关键词 → 任务。顺序即同一位置命中时的优先级。 */
    private static final Map<TaskType, List<String>> KEYWORDS = new LinkedHashMap<>();

    static {
        KEYWORDS.put(TaskType.OVERVIEW, List.of("总览", "概况", "整体情况", "大盘", "总体", "整体舆情"));
        KEYWORDS.put(TaskType.TREND, List.of("趋势", "走势", "变化", "波动"));
        KEYWORDS.put(TaskType.NEGATIVE_REASON, List.of("差评", "负向", "原因", "为什么"));
        KEYWORDS.put(TaskType.ALERT_FOLLOW, List.of("预警", "告警", "跟进"));
        KEYWORDS.put(TaskType.RANKING, List.of("排行", "排名", "最差", "最严重", "哪个商品"));
        KEYWORDS.put(TaskType.SKU_STATUS, List.of("单品状态", "商品状态", "表现如何", "怎么样", "如何"));
        KEYWORDS.put(TaskType.ACTION_ADVICE, List.of("怎么处理", "怎么办", "建议", "措施", "动作", "如何应对"));
    }

    public RoutePlan resolve(RouteInput input) {
        RoutePlan plan = validator.validate(draftOf(input), input);
        return new RoutePlan(plan.routerVersion(), plan.decision(), plan.tasks(), plan.scope(),
                plan.missingFields(), plan.reasonCode(), plan.clarificationQuestion(),
                RouteSource.RULE, plan.requestedTaskCount());
    }

    /** 只产出候选草稿：路由服务可先与待澄清计划合并，再统一过校验器。 */
    public RouteDraft draftOf(RouteInput input) {
        String text = input.text() == null ? "" : input.text();
        return keywordDraft(text, input);
    }

    /** 兜底失败（例如路由已抛异常）时使用：保留已知范围，但明确说明只能按规则理解。 */
    public RoutePlan fallback(RouteInput input, String reasonCode) {
        RoutePlan plan = resolve(input);
        String suffix = "（本次按关键词规则理解需求，可能不如模型准确；如需更细的分析请换个问法。）";
        String question = plan.clarificationQuestion() == null ? null : plan.clarificationQuestion() + suffix;
        return new RoutePlan(plan.routerVersion(), plan.decision(), plan.tasks(), plan.scope(),
                plan.missingFields(), reasonCode == null ? plan.reasonCode() : reasonCode, question,
                RouteSource.RULE_FALLBACK, plan.requestedTaskCount());
    }

    private RouteDraft keywordDraft(String text, RouteInput input) {
        List<TaskType> tasks = detectTasks(text);
        List<ProductRef> products = RouteTextSignals.matchedProducts(text, input.products());
        ScopeKind scopeKind;
        String skuRef = null;
        String categoryRef = null;
        if (products.size() == 1) {
            scopeKind = ScopeKind.SKU;
            skuRef = products.get(0).skuName();
        } else {
            String category = RouteTextSignals.matchedCategory(text, input.categories());
            if (category != null && !"__MULTI__".equals(category)) {
                scopeKind = ScopeKind.CATEGORY;
                categoryRef = category;
            } else if (text.contains("全盘") || text.contains("大盘") || text.contains("所有商品")
                    || text.contains("整体")) {
                scopeKind = ScopeKind.ALL;
            } else {
                scopeKind = ScopeKind.UNRESOLVED;
            }
        }
        Decision decision = tasks.isEmpty() ? Decision.NEEDS_CLARIFICATION : Decision.READY;
        return new RouteDraft(decision, tasks, scopeKind, skuRef, categoryRef, timeOf(text), List.of(), null);
    }

    /** 按关键词在句子中首次出现的位置排序，保留用户表述顺序。 */
    static List<TaskType> detectTasks(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Map<TaskType, Integer> positions = new LinkedHashMap<>();
        for (Map.Entry<TaskType, List<String>> entry : KEYWORDS.entrySet()) {
            for (String keyword : entry.getValue()) {
                int idx = text.indexOf(keyword);
                if (idx >= 0) {
                    positions.merge(entry.getKey(), idx, Math::min);
                }
            }
        }
        // "哪个商品差评最多"问的是排行，不是在问差评原因：没有明确原因词时不要让 RANKING 和
        // NEGATIVE_REASON 双双命中，否则一句话会被拆成两个任务、多花一次工具额度。
        if (positions.containsKey(TaskType.RANKING)
                && !text.contains("原因") && !text.contains("为什么") && !text.contains("负向")) {
            positions.remove(TaskType.NEGATIVE_REASON);
        }
        List<TaskType> ordered = new ArrayList<>(positions.keySet());
        ordered.sort((a, b) -> Integer.compare(positions.get(a), positions.get(b)));
        return List.copyOf(ordered.subList(0, Math.min(ordered.size(), RoutePlanValidator.MAX_TASKS)));
    }

    private TimeSpec timeOf(String text) {
        List<LocalDate> dates = RouteTextSignals.isoDates(text);
        if (dates.size() == 1) {
            return new TimeSpec(TimeKind.EXPLICIT, dates.get(0).toString(), dates.get(0).toString());
        }
        if (dates.size() == 2) {
            return new TimeSpec(TimeKind.EXPLICIT, dates.get(0).toString(), dates.get(1).toString());
        }
        String hint = RouteTextSignals.relativeDateHint(text);
        if (hint == null) {
            return new TimeSpec(TimeKind.DEFAULT, null, null);
        }
        return new TimeSpec(TimeKind.valueOf(hint), null, null);
    }
}
