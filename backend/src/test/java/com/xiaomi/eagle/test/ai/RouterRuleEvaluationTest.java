package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.routing.RouteModels;
import com.xiaomi.eagle.ai.routing.RoutePlanValidator;
import com.xiaomi.eagle.ai.routing.RouterPromptProvider;
import com.xiaomi.eagle.ai.routing.RuleRouteResolver;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6：固定 40 例评测集的**离线规则**结果。
 *
 * <p>这套用例只证明一件事：在没有模型的情况下，规则链路对"说清楚的需求"能给出正确的
 * 决策/任务/范围，对"说不清/越界"的需求不会瞎猜。它**不能**证明真实模型的语义理解准确率，
 * 那需要 `EAGLE_ROUTER_LIVE_TEST=true` 的付费评测，本次未授权执行。
 */
class RouterRuleEvaluationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void ruleRouteMatchesExpectedContractsOnFixedCases() throws Exception {
        JsonNode root;
        try (InputStream in = getClass().getResourceAsStream("/ai/routing/routing-cases.json")) {
            assertNotNull(in, "评测用例必须随测试资源打包");
            root = mapper.readTree(in);
        }
        List<RouteModels.ProductRef> products = new ArrayList<>();
        for (JsonNode p : root.path("products")) {
            List<String> aliases = new ArrayList<>();
            p.path("aliases").forEach(a -> aliases.add(a.asText()));
            products.add(new RouteModels.ProductRef(p.path("id").asLong(), p.path("sku").asText(),
                    p.path("category").asText(), aliases));
        }
        List<String> categories = new ArrayList<>();
        root.path("categories").forEach(c -> categories.add(c.asText()));
        LocalDate datasetStart = LocalDate.parse(root.path("dataset").path("start").asText());
        LocalDate datasetEnd = LocalDate.parse(root.path("dataset").path("end").asText());
        LocalDate datasetDefault = LocalDate.parse(root.path("dataset").path("defaultDate").asText());

        RuleRouteResolver rules = new RuleRouteResolver(new RoutePlanValidator(new RouterPromptProvider()));
        int total = 0;
        List<String> failures = new ArrayList<>();
        Map<String, Integer> byDecision = new LinkedHashMap<>();

        for (JsonNode c : root.path("cases")) {
            total++;
            String id = c.path("id").asText();
            RouteModels.RouteInput input = new RouteModels.RouteInput(c.path("text").asText(),
                    LocalDate.parse(c.path("date").asText()), "REQUEST",
                    datasetStart, datasetEnd, datasetDefault, products, categories, null, null);
            RouteModels.RoutePlan plan = rules.resolve(input);
            JsonNode expect = c.path("expect");
            byDecision.merge(plan.decision().name(), 1, Integer::sum);

            List<String> problems = new ArrayList<>();
            String expectedDecision = expect.path("decision").asText();
            if (!plan.decision().name().equals(expectedDecision)) {
                problems.add("decision=" + plan.decision() + " want " + expectedDecision);
            }
            if (expect.has("reason") && !expect.path("reason").asText().equals(plan.reasonCode())) {
                problems.add("reason=" + plan.reasonCode() + " want " + expect.path("reason").asText());
            }
            if ("READY".equals(expectedDecision)) {
                List<String> wantTasks = new ArrayList<>();
                expect.path("tasks").forEach(t -> wantTasks.add(t.asText()));
                List<String> gotTasks = plan.types().stream().map(Enum::name).toList();
                if (!wantTasks.equals(gotTasks)) {
                    problems.add("tasks=" + gotTasks + " want " + wantTasks);
                }
                if (expect.has("scopeKind")
                        && !expect.path("scopeKind").asText().equals(plan.scope().scopeKind().name())) {
                    problems.add("scope=" + plan.scope().scopeKind() + " want " + expect.path("scopeKind").asText());
                }
                if (expect.has("sku") && !expect.path("sku").asText().equals(plan.scope().canonicalSku())) {
                    problems.add("sku=" + plan.scope().canonicalSku() + " want " + expect.path("sku").asText());
                }
                if (expect.has("category")
                        && !expect.path("category").asText().equals(plan.scope().canonicalCategory())) {
                    problems.add("category=" + plan.scope().canonicalCategory()
                            + " want " + expect.path("category").asText());
                }
                // 范围错但答案"看起来对"最危险：日期也要逐个对。
                if (expect.has("start")) {
                    String got = plan.scope().startDate() == null ? null : plan.scope().startDate().toString();
                    if (!expect.path("start").asText().equals(got)) {
                        problems.add("start=" + got + " want " + expect.path("start").asText());
                    }
                }
                if (expect.has("end")) {
                    String got = plan.scope().endDate() == null ? null : plan.scope().endDate().toString();
                    if (!expect.path("end").asText().equals(got)) {
                        problems.add("end=" + got + " want " + expect.path("end").asText());
                    }
                }
            } else if (!plan.tasks().isEmpty()) {
                problems.add("非 READY 决策不应带可执行任务：" + plan.types());
            }
            if (!problems.isEmpty()) {
                failures.add(id + "「" + c.path("text").asText() + "」→ " + String.join("; ", problems));
            }
        }

        System.out.println("router.rule.eval total=" + total + " passed=" + (total - failures.size())
                + " decisions=" + byDecision);
        failures.forEach(f -> System.out.println("router.rule.eval FAIL " + f));
        assertEquals(40, total, "固定评测集应为 40 例（改题库要同步改断言，不能悄悄减例）");
        assertTrue(failures.isEmpty(), "离线规则评测存在不符合合同的用例：\n" + String.join("\n", failures));
    }
}
