package com.xiaomi.eagle.test;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.entity.AlertRule;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.service.AlertCaseService;
import com.xiaomi.eagle.service.AlertService;
import com.xiaomi.eagle.service.DimensionService;
import com.xiaomi.eagle.service.StatisticsService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 预警边界、去重、版本冲突，以及维度引用保护、模块去重与负向极性。
 */
@SpringBootTest
@Transactional
class BeautyAlertAndDimensionTest {

    @Autowired EntityManager em;
    @Autowired AlertService alerts;
    @Autowired AlertCaseService cases;
    @Autowired DimensionService dimensions;
    @Autowired StatisticsService statistics;

    @Test
    void scanBoundariesAndDedup() {
        Product product = product("演示护肤精华A");
        seedDay(product, LocalDate.of(2026, 11, 12), 9, 3, 18);
        AlertRule rule = rule(product, "40", 20);
        ViewModels.ScanResult first = alerts.scan(LocalDate.of(2026, 11, 12));
        assertEquals(1, first.getCreated());
        assertEquals(0, first.getExisting());
        ViewModels.ScanResult again = alerts.scan(LocalDate.of(2026, 11, 12));
        assertEquals(0, again.getCreated());
        assertEquals(1, again.getExisting());

        alerts.deleteRule(rule.getId());
        em.createQuery("delete from AlertRecord").executeUpdate();
        rule = rule(product, "60", 20);
        assertEquals(1, alerts.scan(LocalDate.of(2026, 11, 12)).getCreated());

        em.createQuery("delete from AlertRecord").executeUpdate();
        alerts.deleteRule(rule.getId());
        rule(product, "60.001", 20);
        assertEquals(0, alerts.scan(LocalDate.of(2026, 11, 12)).getCreated());

        em.createQuery("delete from AlertRecord").executeUpdate();
        alerts.deleteRule(rule.getId());
        rule(product, "40", 31);
        assertEquals(0, alerts.scan(LocalDate.of(2026, 11, 12)).getCreated());

        assertThrows(BusinessException.class, () -> alerts.scan(LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))));
        assertThrows(BusinessException.class, () -> alerts.scan(LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1)));
    }

    @Test
    void handlingVersionAndHistory() {
        AlertRecord r = new AlertRecord();
        r.setDimension("SKU");
        r.setLevel("HIGH");
        r.setTargetName("演示护肤精华A");
        r.setStatus("NEW");
        em.persist(r);
        em.flush();
        assertThrows(BusinessException.class, () -> cases.update(r.getId(), "PROCESSING", "张三", "李四", "开始", r.getVersion() - 1));
        long v0 = r.getVersion();
        AlertRecord processing = cases.update(r.getId(), "PROCESSING", "张三", "李四", "开始核查", v0);
        long v1 = processing.getVersion();
        AlertRecord resolved = cases.update(r.getId(), "RESOLVED", "张三", "李四", "已处理", v1);
        long v2 = resolved.getVersion();
        var detail = cases.detail(r.getId());
        assertEquals(2, ((List<?>) detail.get("history")).size());
        assertEquals("RESOLVED", ((AlertRecord) detail.get("record")).getStatus());
        BusinessException stale = assertThrows(BusinessException.class,
                () -> cases.update(r.getId(), "DISMISSED", "张三", "李四", "过期版本", v1));
        assertEquals(409, stale.getCode());
        assertThrows(BusinessException.class,
                () -> cases.update(r.getId(), "NEW", "张三", "李四", "非法回退", v2));
        assertEquals(2, ((List<?>) cases.detail(r.getId()).get("history")).size());
    }

    @Test
    void dimensionDeleteAndTagLock() {
        Category category = new Category();
        category.setName("护肤精华");
        category.setLevel(1);
        category = dimensions.saveCategory(category);
        Product product = new Product();
        product.setSku("演示护肤精华A");
        product.setTitle("演示护肤精华A");
        product.setCategoryId(category.getId());
        product = dimensions.saveProduct(product);
        Comment comment = new Comment();
        comment.setPlatformCommentId("ref-1");
        comment.setContent("引用保护");
        comment.setSentiment(1);
        comment.setSentimentLabel("好评");
        comment.setProductId(product.getId());
        comment.setCategoryId(category.getId());
        comment.setSku(product.getSku());
        comment.setPublishTime(LocalDateTime.of(2026, 11, 12, 10, 0));
        em.persist(comment);
        em.flush();
        final Long productId = product.getId();
        final Long categoryId = category.getId();
        assertThrows(BusinessException.class, () -> dimensions.deleteProduct(productId));
        assertThrows(BusinessException.class, () -> dimensions.deleteCategory(categoryId));

        Tag parent = dimensions.saveTag(new Tag("产品", 1, null, "NONE"));
        Tag child = dimensions.saveTag(new Tag("保湿负向", 2, parent.getId(), "NEGATIVE"));
        em.persist(new CommentTag(comment.getId(), child.getId()));
        em.flush();
        Tag locked = new Tag(child.getName(), child.getLevel(), child.getParentId(), "POSITIVE");
        locked.setId(child.getId());
        assertThrows(BusinessException.class, () -> dimensions.saveTag(locked));
        Tag rename = new Tag("保湿不佳", child.getLevel(), child.getParentId(), "NEGATIVE");
        rename.setId(child.getId());
        dimensions.saveTag(rename);
        final Long childId = child.getId();
        assertThrows(BusinessException.class, () -> dimensions.deleteTag(childId));
    }

    @Test
    void moduleDedupAndLeafPolarity() {
        Product product = product("演示粉底液A");
        Tag module = tag("产品", 1, null, "NONE");
        Tag leafPos = tag("质地正向", 4, module.getId(), "POSITIVE");
        Tag leafNeg = tag("气味负向", 4, module.getId(), "NEGATIVE");
        // 一条差评同时打两个同模块叶标签：模块只计 1；负向叶按极性计，不因整句差评冒充正向叶
        Comment c = comment(product, "c-mix", -1, LocalDateTime.of(2026, 11, 11, 8, 0));
        em.persist(new CommentTag(c.getId(), leafPos.getId()));
        em.persist(new CommentTag(c.getId(), leafNeg.getId()));
        em.flush();
        MetricQuery q = new MetricQuery();
        q.setStartDate(LocalDate.of(2026, 11, 11));
        q.setEndDate(LocalDate.of(2026, 11, 11));
        List<ViewModels.ModuleRatio> modules = statistics.moduleRatio(q);
        assertEquals(1, modules.size());
        assertEquals(1L, modules.get(0).getTotal());
        List<ViewModels.FocusPoint> focus = statistics.focusPoints(q, 10);
        ViewModels.FocusPoint pos = focus.stream().filter(f -> "质地正向".equals(f.getTagName())).findFirst().orElseThrow();
        ViewModels.FocusPoint neg = focus.stream().filter(f -> "气味负向".equals(f.getTagName())).findFirst().orElseThrow();
        assertEquals(1L, pos.getTotal());
        assertEquals(leafPos.getId(), pos.getTagId());
        assertEquals(0L, pos.getNegativeCount());
        assertEquals(leafNeg.getId(), neg.getTagId());
        assertEquals(1L, neg.getNegativeCount());
    }

    @Test
    void trendFillsEmptyBucketsAndCrossSkuPsi() {
        Product a = product("演示口红A");
        Product b = product("演示口红B");
        seedDay(a, LocalDate.of(2026, 11, 10), 10, 0, 0);
        seedDay(b, LocalDate.of(2026, 11, 12), 0, 0, 10);
        MetricQuery q = new MetricQuery();
        q.setStartDate(LocalDate.of(2026, 11, 10));
        q.setEndDate(LocalDate.of(2026, 11, 12));
        q.setPeriod("day");
        var points = statistics.trend(q);
        assertEquals(3, points.size());
        assertEquals(0L, points.get(1).getTotal());
        assertEquals(null, points.get(1).getPsi());
        var overview = statistics.overview(q);
        // 跨 SKU 先合计 10 好 10 差，PSI=0，而不是两个 SKU PSI 平均
        assertEquals(0.0, overview.getPsi());
        assertEquals(0.0, overview.getIndustryAvgPsi());
    }

    private Product product(String name) {
        Product p = new Product();
        p.setSku(name);
        p.setTitle(name);
        em.persist(p);
        em.flush();
        return p;
    }

    private Tag tag(String name, int level, Long parent, String polarity) {
        Tag t = new Tag(name, level, parent, polarity);
        em.persist(t);
        em.flush();
        return t;
    }

    private void seedDay(Product product, LocalDate day, int good, int mid, int bad) {
        int i = 0;
        for (int n = 0; n < good; n++) comment(product, product.getSku() + day + "-g" + i++, 1, day.atTime(9, n % 50));
        for (int n = 0; n < mid; n++) comment(product, product.getSku() + day + "-m" + i++, 0, day.atTime(10, n % 50));
        for (int n = 0; n < bad; n++) comment(product, product.getSku() + day + "-b" + i++, -1, day.atTime(11, n % 50));
        em.flush();
    }

    private Comment comment(Product product, String id, int sentiment, LocalDateTime time) {
        Comment c = new Comment();
        c.setPlatformCommentId(id);
        c.setContent("模拟评论 " + id);
        c.setSentiment(sentiment);
        c.setSentimentLabel(sentiment > 0 ? "好评" : sentiment < 0 ? "差评" : "中评");
        c.setProductId(product.getId());
        c.setSku(product.getSku());
        c.setPublishTime(time);
        em.persist(c);
        return c;
    }

    private AlertRule rule(Product product, String threshold, int minSample) {
        AlertRule rule = new AlertRule();
        rule.setName("测试规则-" + threshold + "-" + minSample + "-" + System.nanoTime());
        rule.setRuleType("NEGATIVE_RATIO");
        rule.setThreshold(new BigDecimal(threshold));
        rule.setWindowDays(1);
        rule.setMinSample(minSample);
        rule.setDimension("SKU");
        rule.setTargetId(product.getId());
        rule.setTargetName(product.getSku());
        rule.setLevel("HIGH");
        rule.setNotifyChannel("LOCAL");
        rule.setEnabled(true);
        alerts.saveRule(rule);
        return rule;
    }
}
