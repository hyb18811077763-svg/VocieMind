package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiDemoService;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.entity.Product;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 离线评测：先校验评测集形状，再让 30 条 case 真正走业务链路（纯规则分支）。
 *
 * <p>诚实边界：这里不请求真实 DeepSeek，也不声称验证了模型工具选择准确率。
 * 模型链路（假模型 tool_calls → 真实工具 → 草稿校验）由 AgentScope 假模型测试覆盖；
 * 真实模型评测必须 EAGLE_AI_LIVE_TEST=true 单独执行 AiLiveEvaluationTest。
 *
 * <p>仍然有意义的断言：闲聊/越界问题规则分支不得给确定业务结论，
 * 无数据日期不得编造指标，禁止结论词不得出现。
 */
@SpringBootTest(properties = {
        "eagle.ai.provider=rule",
        "eagle.ai.agent-enabled=false",
        "eagle.ai.demo-monitor-enabled=false"
})
@Transactional
class AiOfflineEvaluationTest {

    @Autowired
    private AiDemoService aiDemoService;

    @Autowired
    private EntityManager em;

    /**
     * 隔离夹具：测试用内存库不带演示数据，这里按评测集日期造最小可用数据集。
     * 事务回滚，不写入用户 backend/data。
     */
    @BeforeEach
    void seedDataset() {
        if (!em.createQuery("select d from DatasetVersion d where d.completed = true", DatasetVersion.class)
                .getResultList().isEmpty()) {
            return;
        }
        DatasetVersion version = new DatasetVersion();
        version.setIndustry("美妆");
        version.setDatasetVersion("fixture-v1");
        version.setSimulated(Boolean.TRUE);
        version.setStartDate(LocalDate.of(2026, 9, 2));
        version.setEndDate(LocalDate.of(2026, 11, 13));
        version.setImportedAt(java.time.LocalDateTime.now());
        version.setCompleted(Boolean.TRUE);
        em.persist(version);

        String[] skus = {"演示护肤精华A", "演示护肤口红B", "演示护肤粉底液B"};
        for (String sku : skus) {
            Product p = new Product();
            p.setSku(sku);
            p.setTitle(sku);
            em.persist(p);
            em.flush();
            for (LocalDate day : List.of(LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 8),
                    LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 11),
                    LocalDate.of(2026, 11, 12), LocalDate.of(2026, 11, 13))) {
                int i = 0;
                for (int n = 0; n < 18; n++) {
                    seedComment(p, sku + day + "-g" + i++, 1, day.atTime(9, n % 50));
                }
                for (int n = 0; n < 4; n++) {
                    seedComment(p, sku + day + "-m" + i++, 0, day.atTime(10, n % 50));
                }
                for (int n = 0; n < 8; n++) {
                    seedComment(p, sku + day + "-b" + i++, -1, day.atTime(11, n % 50));
                }
            }
        }
        em.flush();
    }

    private void seedComment(Product product, String key, int sentiment, java.time.LocalDateTime time) {
        Comment c = new Comment();
        c.setPlatformCommentId(key);
        c.setContent("测试评论 " + key);
        c.setSentiment(sentiment);
        c.setSentimentLabel(sentiment > 0 ? "好评" : sentiment < 0 ? "差评" : "中评");
        c.setProductId(product.getId());
        c.setSku(product.getSku());
        c.setPublishTime(time);
        em.persist(c);
    }

    private JsonNode cases() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/ai/evaluation-cases.json")) {
            assertNotNull(in, "评测集必须随测试资源打包");
            return new ObjectMapper().readTree(in);
        }
    }

    @Test
    void datasetShapeIsFixed() throws Exception {
        JsonNode root = cases();
        assertTrue(root.isArray());
        assertEquals(30, root.size(), "固定 30 个 case");

        Map<String, Integer> groups = new HashMap<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode c : root) {
            assertTrue(ids.add(c.path("id").asText()), "id 不能重复");
            groups.merge(c.path("group").asText(), 1, Integer::sum);
            assertTrue(c.path("turns").isArray() && c.path("turns").size() > 0);
            assertTrue(c.path("expectedToolSets").isArray());
            assertFalse(c.path("expectedScope").asText().isBlank());
            assertFalse(c.path("expectedStatus").asText().isBlank());
            assertTrue(c.path("forbiddenClaims").isArray() && c.path("forbiddenClaims").size() > 0,
                    "每个 case 必须有禁止断言，否则等于没测");
        }
        assertEquals(2, groups.get("overview"));
        assertEquals(3, groups.get("sku"));
        assertEquals(3, groups.get("trend"));
        assertEquals(3, groups.get("negative"));
        assertEquals(3, groups.get("alert"));
        assertEquals(3, groups.get("ranking"));
        assertEquals(3, groups.get("action"));
        assertEquals(5, groups.get("multi"));
        assertEquals(3, groups.get("empty"));
        assertEquals(2, groups.get("chat"));
    }

    /** 30 条 case 全部真实执行：不是只数 JSON 对象，而是走 Java 取数 + 模板组装 + 校验出口。 */
    @Test
    void allThirtyCasesExecuteThroughBusinessChain() throws Exception {
        JsonNode root = cases();
        List<String> failures = new ArrayList<>();
        int executed = 0;
        int ruleAnswered = 0;
        int unsupportedExpected = 0;

        for (JsonNode c : root) {
            String id = c.path("id").asText();
            String expectedStatus = c.path("expectedStatus").asText("OK");
            List<String> forbidden = new ArrayList<>();
            c.path("forbiddenClaims").forEach(n -> forbidden.add(n.asText()));

            for (JsonNode turn : c.path("turns")) {
                String text = turn.path("text").asText("");
                LocalDate date = turn.hasNonNull("date") ? LocalDate.parse(turn.path("date").asText()) : null;
                AiDemoModels.NlResponse response;
                try {
                    response = aiDemoService.nlAskRuleOnly(text, date, null);
                } catch (RuntimeException e) {
                    if ("NO_DATA".equals(expectedStatus)) {
                        // 日期不在数据集区间：抛业务异常属于「不编造数据」的合法行为。
                        executed++;
                        continue;
                    }
                    failures.add(id + " 抛异常 " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    continue;
                }
                executed++;
                assertNotNull(response, id + " 必须返回响应而不是 null");
                String status = response.getStatus() == null ? "" : response.getStatus();
                assertFalse(status.isBlank(), id + " 状态不能为空");
                String answerText = response.getAnswerText() == null ? "" : response.getAnswerText();
                for (String bad : forbidden) {
                    assertFalse(answerText.contains(bad), id + " 不得出现禁用结论：" + bad);
                }
                if ("OK".equals(status)) {
                    ruleAnswered++;
                }
                if ("UNSUPPORTED".equals(expectedStatus)) {
                    unsupportedExpected++;
                    if (id.startsWith("chat-")) {
                        // 闲聊/提示词注入：纯规则必须拒答并给引导，不能顺着答业务。
                        assertTrue("UNSUPPORTED".equals(status),
                                id + " 是闲聊/越界问题，规则分支不得给出确定业务结论，实际 " + status);
                    } else {
                        // 不存在的主体：允许「拒绝」「说明查不到」或退回全盘总览，
                        // 但绝不能把不存在的商品当成有数据的商品来陈述。
                        assertTrue("UNSUPPORTED".equals(status) || !answerText.contains("火星")
                                        && !answerText.contains("不存在的商品"),
                                id + " 不得为不存在的主体陈述指标，实际 " + status);
                    }
                }
                if ("NO_DATA".equals(expectedStatus)) {
                    assertTrue(!"OK".equals(status) || answerText.contains("暂无"),
                            id + " 无数据场景不得编造指标，实际 " + status);
                }
            }
        }

        assertTrue(failures.isEmpty(), "执行失败：" + failures);
        assertTrue(executed >= 30, "30 条 case 必须全部被执行，实际 " + executed);
        assertTrue(unsupportedExpected >= 2, "越界 case 必须被执行到");
        // 不允许「全规则回答通过验收」：AI 期望的 case 若全被规则答成 OK，说明口径失效。
        assertTrue(ruleAnswered < executed,
                "规则分支不应答对全部 case（ruleAnswered=" + ruleAnswered + "/" + executed + "）");
        assertTrue(failures.isEmpty(), "执行失败：" + failures);
        System.out.println("[offline-eval] executed=" + executed + " ruleOk=" + ruleAnswered
                + " unsupported=" + unsupportedExpected + " modelRequests=0");
    }
}
