package com.xiaomi.eagle.test.migratedchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiFactsService;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedAgentToolbox;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolBudget;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatProperties;
import com.xiaomi.eagle.ai.migratedchat.MigratedConditionEvaluator;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolGate;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolResultStore;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolSession;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.service.CommentService;
import com.xiaomi.eagle.service.StatisticsService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具取数集成测试：七个工具在真实 MVP 数据服务上跑通。
 *
 * <p>为什么必须集成测：迁移最大的风险不是提示词，而是「工具参数 → 统一查询构造器」这一段。
 * 单测只能证明参数被清洗，这里证明清洗后的参数真的查到了预期的评论集合。
 *
 * <p>断言用的是自己插进去的数据（本期 3 条 2 差评、对比期 2 条 1 差评），不依赖演示数据集，
 * 所以换数据集不会让用例变成「碰巧通过」。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:migratedchat;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "eagle.ai.migrated-chat.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional
class MigratedToolboxIntegrationTest {

    @Autowired
    EntityManager em;
    @Autowired
    AiFactsService facts;
    @Autowired
    StatisticsService statisticsService;
    @Autowired
    CommentService commentService;
    @Autowired
    CommentRepository commentRepository;

    private Long productId;
    private Long categoryId;
    private Long badCommentId;

    @BeforeEach
    void seed() {
        Category category = new Category();
        category.setName("护肤精华");
        category.setLevel(1);
        em.persist(category);
        em.flush();
        categoryId = category.getId();

        Product product = new Product();
        product.setTitle("演示护肤精华A");
        product.setSku("beauty-demo-0-a");
        product.setCategoryId(categoryId);
        em.persist(product);
        em.flush();
        productId = product.getId();

        Tag parent = new Tag("包装", 3, null, null);
        em.persist(parent);
        Tag negative = new Tag("包装破损", 4, parent.getId(), "NEGATIVE");
        em.persist(negative);
        em.flush();

        // 本期 2026-11-01~11-07：2 差评 1 好评
        badCommentId = comment("c-1", "包装破损，瓶子漏了一手", -1, LocalDateTime.of(2026, 11, 5, 10, 0));
        commentWithTag("c-2", "味道刺鼻，不敢用了", -1, LocalDateTime.of(2026, 11, 6, 9, 0), negative.getId());
        comment("c-3", "质地很好，会回购", 1, LocalDateTime.of(2026, 11, 4, 8, 0));
        // 对比期 2026-10-25~10-31：1 差评 1 好评
        comment("c-4", "包装还行", 1, LocalDateTime.of(2026, 10, 28, 8, 0));
        comment("c-5", "上次买的有破损", -1, LocalDateTime.of(2026, 10, 29, 8, 0));
        em.flush();
    }

    private Long comment(String platformId, String content, int sentiment, LocalDateTime time) {
        Comment comment = new Comment();
        comment.setPlatformCommentId(platformId);
        comment.setContent(content);
        comment.setSku("beauty-demo-0-a");
        comment.setProductId(productId);
        comment.setCategoryId(categoryId);
        comment.setSentiment(sentiment);
        comment.setPublishTime(time);
        em.persist(comment);
        em.flush();
        return comment.getId();
    }

    private void commentWithTag(String platformId, String content, int sentiment, LocalDateTime time,
                                Long tagId) {
        Long id = comment(platformId, content, sentiment, time);
        em.persist(new CommentTag(id, tagId));
        em.flush();
    }

    private MigratedToolSession session() {
        QueryScope scope = new QueryScope("护肤精华A", "beauty-demo-0-a", productId, "护肤精华", categoryId,
                null, null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 7),
                LocalDate.of(2026, 10, 25), LocalDate.of(2026, 10, 31), "day");
        RoutePlan plan = new RoutePlan("plan-1", "session-1", "req-1", Template.COMPARISON, scope,
                List.of(), List.of(),
                Set.of(ToolName.SEARCH_REVIEWS, ToolName.SUMMARIZE_METRICS, ToolName.GET_TREND,
                        ToolName.COMPARE_PERIODS, ToolName.TAG_BREAKDOWN, ToolName.PRODUCT_RANKING,
                        ToolName.REVIEW_DETAIL, ToolName.FINALIZE_ANSWER),
                Set.of("metrics", "comparison", "evidence"),
                new ToolBudget(6, 8, 4000L, 16000L), Map.of("compareWindowAvailable", true), "v1");
        AiRunContext ctx = new AiRunContext("req-1", "owner", "session-1",
                System.currentTimeMillis(), 20000L, 8, 4, event -> {
        });
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedChatProperties props = new MigratedChatProperties();
        MigratedToolSession session = new MigratedToolSession(plan, ctx,
                new MigratedToolGate(props), store, new ObjectMapper(), props,
                new MigratedConditionEvaluator(props));
        return session;
    }

    private MigratedAgentToolbox toolbox(MigratedToolSession session) {
        return new MigratedAgentToolbox(session, facts, statisticsService, commentService,
                commentRepository, new MigratedChatProperties());
    }

    @Test
    void summarizeMetricsUsesUnifiedQueryBuilder() {
        MigratedToolSession session = session();
        String json = toolbox(session).summarizeMetrics(null, null);
        assertTrue(json.contains("\"totalComments\":3"), json);
        assertTrue(json.contains("\"badCount\":2"), json);
        assertEquals(3L, ((Number) session.store().metrics().get("totalComments")).longValue());
    }

    @Test
    void comparePeriodsReadsBothWindows() {
        MigratedToolSession session = session();
        String json = toolbox(session).comparePeriods(null, null, null, null);
        assertTrue(json.contains("\"currentStart\":\"2026-11-01\""), json);
        assertTrue(json.contains("\"baselineStart\":\"2026-10-25\""), json);
        assertEquals(2L, ((Number) session.store().metrics().get("badCount")).longValue());
        assertTrue(session.store().providedOutputs().contains("comparison"));
    }

    @Test
    void searchReviewsReturnsQueriedIdsOnly() {
        MigratedToolSession session = session();
        String json = toolbox(session).searchReviews(null, -1, null, null, 10);
        assertTrue(json.contains("包装破损"), json);
        assertEquals(2, session.store().reviewIds().size());
        assertTrue(session.store().reviewIds().contains(String.valueOf(badCommentId)));
    }

    @Test
    void reviewDetailRejectsCommentOutsideThisRun() {
        MigratedToolSession session = session();
        toolbox(session).searchReviews(null, -1, null, null, 10);
        String ok = toolbox(session).reviewDetail(String.valueOf(badCommentId));
        assertTrue(ok.contains("包装破损"), ok);
        String denied = toolbox(session).reviewDetail("999999");
        assertTrue(denied.contains("REVIEW_NOT_FOUND") || denied.contains("REVIEW_OUT_OF_SCOPE"), denied);
    }

    @Test
    void tagBreakdownKeepsShareAndTagBadRateApart() {
        MigratedToolSession session = session();
        String json = toolbox(session).tagBreakdown(null, null, 5);
        assertTrue(json.contains("\"negativeTotal\""), json);
        List<Map<String, Object>> rows = session.store().tags();
        assertFalse(rows.isEmpty(), "演示数据应有负向标签");
        Map<String, Object> first = rows.get(0);
        double negativeCount = ((Number) first.get("negativeCount")).doubleValue();
        double negativeTotal = ((Number) first.get("negativeTotal")).doubleValue();
        double tagTotal = ((Number) first.get("tagTotal")).doubleValue();
        assertEquals(negativeCount / negativeTotal * 100d, ((Number) first.get("sharePct")).doubleValue(), 0.51d);
        assertEquals(negativeCount / tagTotal * 100d, ((Number) first.get("tagBadRate")).doubleValue(), 0.51d);
        // 两个分母不同：占比的分母是同范围全部负面评论，差评率的分母是该标签下全部评论。
        assertTrue(((Number) first.get("sharePct")).doubleValue()
                != ((Number) first.get("tagBadRate")).doubleValue());
    }

    @Test
    void reviewDetailRejectsWhenEvidenceSetIsEmpty() {
        MigratedToolSession session = session();
        String denied = toolbox(session).reviewDetail(String.valueOf(badCommentId));
        assertTrue(denied.contains("REVIEW_OUT_OF_SCOPE"), denied);
        assertTrue(session.store().evidence().isEmpty());
    }

    @Test
    void tagBreakdownAndRankingReturnRealRows() {
        MigratedToolSession session = session();
        String tags = toolbox(session).tagBreakdown(null, null, 5);
        assertTrue(tags.contains("tags"), tags);
        String ranking = toolbox(session).productRanking(null, null, 5);
        assertTrue(ranking.contains("beauty-demo-0-a"), ranking);
        assertEquals(1, session.store().ranking().size());
    }

    @Test
    void trendReturnsDailyPoints() {
        MigratedToolSession session = session();
        String json = toolbox(session).getTrend(null, null, "day");
        assertTrue(json.contains("\"series\""), json);
        assertTrue(session.store().providedOutputs().contains("chart"));
    }
}
