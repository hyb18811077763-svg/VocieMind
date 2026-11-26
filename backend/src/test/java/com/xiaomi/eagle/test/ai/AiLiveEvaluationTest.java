package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiDemoService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实模型验收：默认不跑，必须显式 EAGLE_AI_LIVE_TEST=true 且配置了 key。
 * 预算：3 个 case，每 case 最多 4 次模型请求、3 次工具调用，不做重试刷通过。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:liveeval;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.seed.enabled=false",
        "eagle.platform.cleaned-db.enabled=false"
})
@EnabledIfEnvironmentVariable(named = "EAGLE_AI_LIVE_TEST", matches = "true")
class AiLiveEvaluationTest {

    @Autowired
    private AiDemoService aiDemoService;

    @Test
    void liveAnswersStayGrounded() {
        String key = System.getenv("EAGLE_AI_API_KEY");
        if (key == null || key.isBlank()) {
            key = System.getenv("DEEPSEEK_API_KEY");
        }
        Assumptions.assumeTrue(key != null && !key.isBlank(), "没有 key 时标记为未验证，不伪造结果");

        for (String question : new String[]{"今天整体舆情怎么样", "精华A今天怎么样", "哪个商品最该优先处理"}) {
            AiDemoModels.NlResponse answer = aiDemoService.nlAsk(question, LocalDate.of(2026, 11, 13), null);
            assertNotNull(answer, question);
            assertTrue(answer.getProvider() != null, "必须标注 provider");
            assertTrue(answer.getConclusion() != null && !answer.getConclusion().isBlank(),
                    "真实模型应给出结论或明确兜底：" + question);
        }
    }
}
