package com.xiaomi.eagle.test.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolBudget;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatProperties;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolException;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolGate;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具门禁：白名单、日期范围、行数上限、口径注入。
 *
 * <p>断言的是「拒绝码」而不是异常文案——拒绝码会进审计与前端过程条，是真正的契约。
 */
class MigratedToolGateTest {

    private static final LocalDate START = LocalDate.of(2026, 11, 1);
    private static final LocalDate END = LocalDate.of(2026, 11, 7);

    private final MigratedToolGate gate = new MigratedToolGate(new MigratedChatProperties());

    private RoutePlan plan(Set<ToolName> allowed) {
        QueryScope scope = new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L,
                null, null, START, END, START.minusDays(7), START.minusDays(1), "day");
        return new RoutePlan("plan-1", "session-1", "req-1", Template.COMMENT_LIST, scope,
                List.of(), List.of(), allowed, Set.of("evidence"),
                new ToolBudget(5, 6, 4000L, 16000L), Map.of(), "v1");
    }

    @Test
    void rejectsToolOutsideWhitelist() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS, ToolName.FINALIZE_ANSWER));
        MigratedToolException error = assertThrows(MigratedToolException.class,
                () -> gate.normalize(ToolName.PRODUCT_RANKING, Map.of(), plan));
        assertEquals("TOOL_NOT_ALLOWED", error.reasonCode());
    }

    @Test
    void rejectsDateOutsidePlanInsteadOfClamping() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        MigratedToolException error = assertThrows(MigratedToolException.class,
                () -> gate.normalize(ToolName.SEARCH_REVIEWS, Map.of("endDate", "2026-12-31"), plan));
        assertEquals("DATE_OUT_OF_PLAN", error.reasonCode());
    }

    @Test
    void rejectsOneDayEarlyOrLateEvenIfInsideDatasetRange() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        // 早一天 / 晚一天都不能悄悄扩大或挪动计划窗口。
        assertEquals("DATE_OUT_OF_PLAN", assertThrows(MigratedToolException.class,
                () -> gate.normalize(ToolName.SEARCH_REVIEWS, Map.of("startDate", "2026-10-31"), plan))
                .reasonCode());
        assertEquals("DATE_OUT_OF_PLAN", assertThrows(MigratedToolException.class,
                () -> gate.normalize(ToolName.SEARCH_REVIEWS, Map.of("endDate", "2026-11-08"), plan))
                .reasonCode());
    }

    @Test
    void rejectsMalformedDate() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        MigratedToolException error = assertThrows(MigratedToolException.class,
                () -> gate.normalize(ToolName.SEARCH_REVIEWS, Map.of("startDate", "上周"), plan));
        assertEquals("INVALID_ARGUMENT", error.reasonCode());
    }

    @Test
    void clampsLimitToConfiguredMaximum() {
        MigratedChatProperties properties = new MigratedChatProperties();
        properties.setMaxReviewRows(20);
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        Map<String, Object> args = new MigratedToolGate(properties)
                .normalize(ToolName.SEARCH_REVIEWS, Map.of("limit", 999), plan);
        assertEquals(20, args.get("limit"));
    }

    @Test
    void overridesModelScopeWithPlanScope() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        Map<String, Object> args = gate.normalize(ToolName.SEARCH_REVIEWS,
                Map.of("sku", "别的商品", "category", "口红"), plan);
        assertEquals("beauty-demo-0-a", args.get("sku"));
        assertEquals("护肤精华", args.get("category"));
    }

    @Test
    void injectsPlanWindowWhenModelOmitsDates() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        Map<String, Object> args = gate.normalize(ToolName.SEARCH_REVIEWS, Map.of(), plan);
        // 日期由 Java 注入：模型不传时也必须落在计划窗口上，工具不再自己算一套。
        assertEquals("2026-11-01", args.get("startDate"));
        assertEquals("2026-11-07", args.get("endDate"));
    }

    @Test
    void acceptsDatesThatMatchPlanExactly() {
        RoutePlan plan = plan(Set.of(ToolName.SEARCH_REVIEWS));
        Map<String, Object> args = gate.normalize(ToolName.SEARCH_REVIEWS,
                Map.of("startDate", "2026-11-01", "endDate", "2026-11-07"), plan);
        assertEquals("2026-11-01", args.get("startDate"));
        assertEquals("2026-11-07", args.get("endDate"));
    }
}
