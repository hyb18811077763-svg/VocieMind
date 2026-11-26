package com.xiaomi.eagle.test.warning;

import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.AlertRecordRepository;
import com.xiaomi.eagle.service.WarningTrialService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 预警试算验收：阈值边界、最小样本量、无写入。
 *
 * <p>这三条正是文档点名的验收项。试算若非只读，用户每点一次就会多出预警记录，
 * 所以「调用前后记录数不变」必须是断言，而不是注释里的承诺。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:warningtrial;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional
class WarningTrialServiceTest {

    @Autowired
    WarningTrialService service;
    @Autowired
    EntityManager em;
    @Autowired
    AlertRecordRepository alertRecordRepository;

    @BeforeEach
    void seed() {
        // 窗口内 20 条：5 条差评 = 25%
        for (int i = 0; i < 20; i++) {
            Comment comment = new Comment();
            comment.setPlatformCommentId("wt-" + i);
            comment.setContent("试算样本 " + i);
            comment.setSku("beauty-demo-0-a");
            comment.setSentiment(i < 5 ? -1 : (i < 8 ? 0 : 1));
            comment.setPublishTime(LocalDateTime.of(2026, 11, 1 + (i % 6), 10, 0));
            em.persist(comment);
        }
        em.flush();
    }

    private WarningTrialService.TrialRequest request(Double threshold, Integer minSample) {
        return new WarningTrialService.TrialRequest("beauty-demo-0-a", null, null,
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 7), threshold, minSample);
    }

    @Test
    void hitsWhenBadRateExceedsThreshold() {
        Map<String, Object> result = service.trial(request(5.0d, 10));
        assertEquals(20L, ((Number) result.get("sample")).longValue());
        assertEquals(5L, ((Number) result.get("badCount")).longValue());
        assertEquals(25.0d, ((Number) result.get("badRate")).doubleValue(), 0.01d);
        assertTrue((Boolean) result.get("hit"));
        assertTrue(String.valueOf(result.get("reasons")).contains("高于阈值"));
    }

    @Test
    void staysQuietOnThresholdBoundary() {
        // 阈值正好等于 25%：不算「高于」，避免边界处反复告警。
        Map<String, Object> result = service.trial(request(25.0d, 10));
        assertFalse((Boolean) result.get("hit"));
        assertTrue(String.valueOf(result.get("reasons")).contains("未超过阈值"));
    }

    @Test
    void refusesToJudgeWhenSampleTooSmall() {
        Map<String, Object> result = service.trial(request(5.0d, 30));
        assertFalse((Boolean) result.get("hit"));
        assertTrue(String.valueOf(result.get("reasons")).contains("低于最小样本量"));
    }

    @Test
    void trialWritesNothing() {
        long before = alertRecordRepository.count();
        service.trial(request(5.0d, 10));
        service.trial(request(1.0d, 1));
        assertEquals(before, alertRecordRepository.count());
    }

    @Test
    void evidenceUsesAlertOwnWindowAndTarget() {
        AlertRecord record = new AlertRecord();
        record.setRuleName("差评率超阈值");
        record.setDimension("SKU");
        record.setTargetName("beauty-demo-0-a");
        record.setMetricName("BAD_RATE");
        record.setMetricValue(25.0d);
        record.setThreshold(5.0d);
        record.setLevel("HIGH");
        record.setMessage("差评率 25% 超过阈值 5%");
        record.setWindowStart(LocalDate.of(2026, 11, 1));
        record.setWindowEnd(LocalDate.of(2026, 11, 7));
        em.persist(record);
        em.flush();

        Map<String, Object> evidence = service.evidence(record.getId());
        assertEquals("SKU", evidence.get("dimension"));
        assertEquals(5.0d, ((Number) evidence.get("threshold")).doubleValue(), 0.01d);
        assertEquals(5, ((java.util.List<?>) evidence.get("samples")).size());
        Map<?, ?> window = (Map<?, ?>) evidence.get("window");
        assertEquals("2026-11-01", window.get("start"));
        assertEquals("2026-11-07", window.get("end"));
    }
}
