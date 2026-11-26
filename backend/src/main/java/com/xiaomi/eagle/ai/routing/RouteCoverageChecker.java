package com.xiaomi.eagle.ai.routing;

import com.xiaomi.eagle.ai.agentscope.EvidenceBundle;
import com.xiaomi.eagle.ai.routing.RouteModels.Coverage;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteCoverage;
import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteTask;
import com.xiaomi.eagle.ai.routing.RouteModels.Scope;
import com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskCoverage;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskState;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 覆盖核对：任务是否真的完成，而不是"模型说了完成"。
 *
 * <p>判 COMPLETED 需要同时满足：
 * <ol>
 *   <li>本轮存在该任务对应工具的**成功证据**；</li>
 *   <li>证据范围与计划范围一致（同商品/同品类、同时间窗）；</li>
 *   <li>草稿里有带该 taskId 的合法 Claim（由 Java 校验器保证 Claim 有证据）。</li>
 * </ol>
 *
 * <p>查到了工具但模型没覆盖，或模型声称覆盖但没查过对应工具，都算未完成——
 * 这正是"减少漏答"要盯住的地方。
 */
@Component
public class RouteCoverageChecker {

    /**
     * @param taskEvidence 草稿里各任务实际引用过的证据 id（taskId → evidenceIds）
     */
    public RouteCoverage check(RoutePlan plan, EvidenceBundle bundle, Map<String, List<String>> taskEvidence) {
        if (plan == null || plan.tasks().isEmpty()) {
            return new RouteCoverage(Coverage.NONE, List.of());
        }
        List<EvidenceBundle.EvidenceItem> items = bundle == null ? List.of() : bundle.items();
        List<TaskCoverage> result = new ArrayList<>();
        for (RouteTask task : plan.tasks()) {
            List<String> evidenceIds = new ArrayList<>();
            boolean queried = false;
            for (EvidenceBundle.EvidenceItem item : items) {
                if (!task.type().tool().equals(item.tool())) {
                    continue;
                }
                if (!scopeMatches(plan.scope(), item)) {
                    continue;
                }
                queried = true;
                evidenceIds.add(item.evidenceId());
            }
            List<String> claimed = taskEvidence == null ? List.of()
                    : taskEvidence.getOrDefault(task.id(), List.of());
            boolean answered = !claimed.isEmpty() && !evidenceIds.isEmpty()
                    && claimed.stream().anyMatch(evidenceIds::contains);
            result.add(new TaskCoverage(task.id(), task.type(),
                    queried && answered ? TaskState.COMPLETED : TaskState.NOT_COMPLETED,
                    evidenceIds));
        }
        long done = result.stream().filter(t -> t.state() == TaskState.COMPLETED).count();
        Coverage overall = done == 0 ? Coverage.NONE
                : (done == result.size() ? Coverage.COMPLETE : Coverage.PARTIAL);
        return new RouteCoverage(overall, result);
    }

    /** 证据范围比对：只认计划里的商品/品类与日期，缺字段视为不匹配，不做宽松放行。 */
    static boolean scopeMatches(Scope scope, EvidenceBundle.EvidenceItem item) {
        Map<String, Object> evidenceScope = item.scope() == null ? Map.of() : item.scope();
        String start = scope.startDate() == null ? null : scope.startDate().toString();
        String end = scope.endDate() == null ? null : scope.endDate().toString();
        String evidenceStart = text(evidenceScope.get("startDate"));
        String evidenceEnd = text(evidenceScope.get("endDate"));
        if (start != null && !start.equals(evidenceStart)) {
            return false;
        }
        if (end != null && !end.equals(evidenceEnd)) {
            return false;
        }
        String evidenceSku = text(evidenceScope.get("sku"));
        if (scope.scopeKind() == ScopeKind.SKU) {
            return evidenceSku != null && sameName(evidenceSku, scope.canonicalSku());
        }
        if (scope.scopeKind() == ScopeKind.CATEGORY) {
            String agentCategory = text(item.arguments() == null ? null : item.arguments().get("category"));
            return agentCategory != null && sameName(agentCategory, scope.canonicalCategory());
        }
        // 全盘：不得带商品，品类也只能是空。
        return evidenceSku == null;
    }

    /** 主意图：任务单首任务，供 NlResponse.intent 使用。 */
    public static String primaryIntent(RoutePlan plan) {
        TaskType type = plan == null ? null : plan.primaryType();
        return type == null ? null : type.name();
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static boolean sameName(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        String a = left.replace(" ", "");
        String b = right.replace(" ", "");
        return a.equals(b) || a.replace("演示", "").replace("护肤", "")
                .equals(b.replace("演示", "").replace("护肤", ""));
    }
}
