package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectScheduleStatus;
import com.xiaomi.eagle.collect.caifeng.CollectScheduleStatusService;
import com.xiaomi.eagle.collect.caifeng.CollectScheduleTick;
import com.xiaomi.eagle.collect.caifeng.CollectSchedulerState;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.entity.CrawlSchedule;
import com.xiaomi.eagle.repository.CrawlScheduleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 调度状态与数据源映射的契约：
 * 计划 enabled=true 不能代表「会自动跑」；平台没有正式数据源映射时必须是配置错误，
 * 不许静默退回 demo 源。
 */
class ScheduleConfigTest {

    @Test
    void schedulerSwitchOffIsReportedEvenWhenPlansAreEnabled() {
        CollectV3Properties properties = new CollectV3Properties();
        properties.setEnabled(true);
        properties.setSchedulerEnabled(false);
        CollectScheduleStatus status = status(properties, false, List.of(enabledPlan()));

        assertTrue(status.v3Enabled());
        assertFalse(status.schedulerEnabled());
        assertFalse(status.effective());
        assertFalse(status.running());
        assertEquals(1, status.enabledPlanCount(), "计划确实已启用");
        assertTrue(status.reason().contains("scheduler-enabled"), status.reason());
    }

    @Test
    void v3DisabledIsReportedFirst() {
        CollectV3Properties properties = new CollectV3Properties();
        properties.setEnabled(false);
        properties.setSchedulerEnabled(true);
        CollectScheduleStatus status = status(properties, true, List.of());

        assertFalse(status.effective());
        assertTrue(status.reason().contains("eagle.collect.v3.enabled=false"), status.reason());
        assertEquals(0, status.planCount());
    }

    @Test
    void schedulerConfiguredButNotAssembledIsReported() {
        CollectV3Properties properties = new CollectV3Properties();
        properties.setEnabled(true);
        properties.setSchedulerEnabled(true);
        CollectScheduleStatus status = status(properties, false, List.of());

        assertTrue(status.schedulerEnabled());
        assertFalse(status.schedulerBeanPresent());
        assertFalse(status.effective());
        assertTrue(status.reason().contains("未装配"), status.reason());
    }

    @Test
    void platformWithoutMappingNeverFallsBackToDemo() {
        CollectV3Properties properties = new CollectV3Properties();
        properties.getSources().put("demo", source());
        properties.setDefaultSourceName("demo");

        assertNull(properties.sourceForPlatform("京东"));
        assertTrue(properties.sourceIssueForPlatform("京东").contains("未配置正式数据源映射"));
        assertTrue(properties.sourceIssueForPlatform("京东").contains("demo"));

        properties.getPlatformSources().add("京东=demo");
        assertEquals("demo", properties.sourceForPlatform("京东"));
        assertNull(properties.sourceIssueForPlatform("京东"));
    }

    @Test
    void mappedSourceMustExistInSources() {
        CollectV3Properties properties = new CollectV3Properties();
        properties.getSources().put("demo", source());
        properties.getPlatformSources().add("天猫=tmall");

        assertNull(properties.sourceForPlatform("天猫"));
        assertTrue(properties.sourceIssueForPlatform("天猫").contains("未在 eagle.collect.v3.sources 中登记"));
    }

    @Test
    void demoFallbackOnlyWhenExplicitlyEnabled() {
        CollectV3Properties properties = new CollectV3Properties();
        properties.getSources().put("demo", source());
        properties.setDefaultSourceName("demo");

        assertNull(properties.sourceForPlatform("京东"));
        properties.setAllowDefaultSourceFallback(true);
        assertEquals("demo", properties.sourceForPlatform("京东"));
    }

    // ------------------------------------------------------------------ 工具

    @SuppressWarnings("unchecked")
    private CollectScheduleStatus status(CollectV3Properties properties, boolean beanPresent,
                                        List<CrawlSchedule> plans) {
        CrawlScheduleRepository repository = mock(CrawlScheduleRepository.class);
        when(repository.findAllByOrderByIdDesc()).thenReturn(plans);
        ObjectProvider<CollectScheduleTick> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(beanPresent ? mock(CollectScheduleTick.class) : null);
        return new CollectScheduleStatusService(properties, new CollectSchedulerState(), repository, provider)
                .status();
    }

    private CrawlSchedule enabledPlan() {
        CrawlSchedule s = new CrawlSchedule();
        s.setName("计划");
        s.setPlatform("京东");
        s.setEnabled(true);
        return s;
    }

    private CollectV3Properties.SourceDefinition source() {
        CollectV3Properties.SourceDefinition def = new CollectV3Properties.SourceDefinition();
        def.setSource("HTTP");
        def.setBaseUrl("http://127.0.0.1:8080/api/collect/demo-source/reviews");
        def.setTargetTemplate("http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}");
        return def;
    }
}
