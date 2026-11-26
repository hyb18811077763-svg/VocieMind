package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectBatch;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectScheduleStatus;
import com.xiaomi.eagle.collect.caifeng.CollectScheduleStatusService;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.CrawlSchedule;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.ChannelRepository;
import com.xiaomi.eagle.repository.CrawlScheduleRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.service.CrawlScheduleService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 定时采集验收：到期扫描只建一个批次、停用不建、重启后按已到期时间恢复且不重复、
 * 试跑不顺延下次执行、平台无数据源映射直接报配置错误。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        // 试跑要求调度开关打开（与界面禁用口径一致）；扫描间隔拉长，测试里手动调 runDueSchedules
        "eagle.collect.v3.scheduler-enabled=true",
        "eagle.collect.v3.scheduler-interval-ms=3600000",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.sources.demo.source=HTTP",
        "eagle.collect.v3.sources.demo.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}",
        "eagle.collect.v3.platform-sources[0]=京东=demo",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:schedule_trigger;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class ScheduleTriggerTest {

    @Autowired
    private CrawlScheduleService scheduleService;
    @Autowired
    private CollectScheduleStatusService statusService;
    @Autowired
    private CrawlScheduleRepository schedules;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private ChannelRepository channels;
    @Autowired
    private ProductRepository products;

    @AfterEach
    void clean() {
        outbox.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        schedules.deleteAll();
        products.deleteAll();
        channels.deleteAll();
    }

    @Test
    void dueScanCreatesOneBatchPerWindowAndDoesNotRepeat() {
        Long channelId = channel("京东");
        product("9301", channelId, 5L);
        CrawlSchedule plan = plan("每小时抓评论", "京东", 5L, "HOURLY", "07:05");
        LocalDateTime due = LocalDateTime.now(CollectContracts.BUSINESS_ZONE).minusMinutes(2);
        makeDue(plan.getId(), due);

        assertEquals(1, scheduleService.runDueSchedules(), "到期计划应提交一个批次");
        assertEquals(1, batches.count(), "一个时间窗只允许一个批次");

        CrawlSchedule after = schedules.findById(plan.getId()).orElseThrow();
        CollectBatch batch = batches.findById(after.getLastBatchId()).orElseThrow();
        assertEquals("SUBMITTED", after.getLastTriggerStatus(), "「批次已提交」用独立状态表达");
        assertEquals("SCHEDULE", batch.getTriggerType());
        assertEquals(CollectBatchService.scheduleTriggerKey(plan.getId(), due), batch.getTriggerKey(),
                "唯一键 = 计划 + 到期时间所在时间窗");
        assertTrue(after.getNextRunTime().isAfter(LocalDateTime.now(CollectContracts.BUSINESS_ZONE)),
                "触发后下次执行时间顺延");

        // 再扫一轮：已顺延，不再触发
        assertEquals(0, scheduleService.runDueSchedules());
        assertEquals(1, batches.count());
    }

    @Test
    void rescanOfSameWindowAfterRestartReusesSubmittedBatch() {
        Long channelId = channel("京东");
        product("9302", channelId, 6L);
        CrawlSchedule plan = plan("重启恢复计划", "京东", 6L, "DAILY", "03:00");
        LocalDateTime due = LocalDateTime.now(CollectContracts.BUSINESS_ZONE).minusMinutes(3);
        makeDue(plan.getId(), due);
        assertEquals(1, scheduleService.runDueSchedules());
        CollectBatch first = batches.findAll().get(0);
        assertEquals(1, schedules.findById(plan.getId()).orElseThrow().getRunCount());

        // 模拟「批次已提交但 nextRunTime 没落库就崩溃」：重启后同一窗口再扫一次
        makeDue(plan.getId(), due);
        assertEquals(0, scheduleService.runDueSchedules(), "命中已有批次不算新提交");
        assertEquals(1, batches.count(), "同一窗口不得建第二个批次");

        CrawlSchedule after = schedules.findById(plan.getId()).orElseThrow();
        assertEquals("DEDUPED", after.getLastTriggerStatus());
        assertEquals(first.getId(), after.getLastBatchId(), "仍指向原批次");
        assertEquals(1, after.getRunCount(), "去重命中不增加执行次数");
    }

    @Test
    void disabledPlanIsNotTriggeredEvenWhenDue() {
        Long channelId = channel("京东");
        product("9303", channelId, 7L);
        CrawlSchedule plan = plan("停用计划", "京东", 7L, "DAILY", "04:00");
        scheduleService.toggle(plan.getId(), false);
        // 即使绕过 toggle 把到期时间改成过去，停用的计划也不能建批次
        makeDue(plan.getId(), LocalDateTime.now(CollectContracts.BUSINESS_ZONE).minusMinutes(5));

        assertEquals(0, scheduleService.runDueSchedules());
        assertEquals(0, batches.count(), "停用后不新建批次");
    }

    @Test
    void trialRunDoesNotShiftNextRunAndRepeatsWithinMinuteHitSameBatch() {
        Long channelId = channel("京东");
        product("9304", channelId, 8L);
        CrawlSchedule plan = plan("试跑计划", "京东", 8L, "DAILY", "05:30");
        LocalDateTime before = schedules.findById(plan.getId()).orElseThrow().getNextRunTime();
        assertNotNull(before);

        String message = scheduleService.runNow(plan.getId());
        assertTrue(message.contains("已提交采集批次"), message);

        CrawlSchedule after = schedules.findById(plan.getId()).orElseThrow();
        assertEquals(before, after.getNextRunTime(), "手动试跑不得推迟 nextRunAt");
        assertEquals("SUBMITTED", after.getLastTriggerStatus());
        assertNotNull(after.getLastBatchId());

        // 同一分钟内重复点试跑：命中同一个批次，不重复建
        scheduleService.runNow(plan.getId());
        assertEquals(1, batches.count());
        assertEquals("DEDUPED", schedules.findById(plan.getId()).orElseThrow().getLastTriggerStatus());
        assertEquals(before, schedules.findById(plan.getId()).orElseThrow().getNextRunTime());
    }

    @Test
    void platformWithoutSourceMappingIsConfigErrorNotDemoFallback() {
        Long channelId = channel("天猫");
        product("9305", channelId, 9L);
        CrawlSchedule plan = plan("未映射平台计划", "天猫", 9L, "DAILY", "06:00");

        CrawlSchedule view = scheduleService.list().stream()
                .filter(s -> s.getId().equals(plan.getId())).findFirst().orElseThrow();
        assertNull(view.getPlatformSource());
        // 来源解析统一到 CollectSourceResolver 后，提示语变成「没有绑定采集来源」并指路到页面上新；
        // 断言仍然只认「解析不到 + 不许回退 demo」，不锁死具体措辞。
        assertTrue(view.getPlatformSourceIssue().contains("没有绑定采集来源"), view.getPlatformSourceIssue());
        assertTrue(view.getManualRunBlockedReason().contains("采集来源"), view.getManualRunBlockedReason());

        BusinessException e = assertThrows(BusinessException.class, () -> scheduleService.runNow(plan.getId()));
        assertTrue(e.getMessage().contains("没有绑定采集来源"), e.getMessage());
        assertTrue(!e.getMessage().contains("已提交"), "不得回退 demo 源后假装提交成功");
        assertEquals(0, batches.count());
    }

    @Test
    void submittedBatchAndArchivedResultAreReportedSeparately() {
        Long channelId = channel("京东");
        product("9306", channelId, 10L);
        CrawlSchedule plan = plan("回显字段计划", "京东", 10L, "DAILY", "07:30");
        scheduleService.runNow(plan.getId());

        CrawlSchedule submitted = scheduleService.list().stream()
                .filter(s -> s.getId().equals(plan.getId())).findFirst().orElseThrow();
        assertEquals("SUBMITTED", submitted.getLastTriggerStatus());
        assertEquals("NOT_STARTED", submitted.getArchiveStatus(), "刚提交时还没有归档结果");
        assertEquals(0, submitted.getArchivedComments());
        assertNotNull(submitted.getNextRunAt(), "nextRunAt 与 nextRunTime 同源");
        assertEquals(submitted.getNextRunTime(), submitted.getNextRunAt());
        assertNotNull(submitted.getCronExpr());
        assertNotNull(submitted.getFrequencyText());
        assertTrue(submitted.getProductScope().contains("全部商品"), submitted.getProductScope());

        // 归档完成（任务 SUCCESS + 归档条数）后：提交状态不变，归档结果单独前进
        CollectBatch batch = batches.findById(submitted.getLastBatchId()).orElseThrow();
        batch.setStatus("SUCCESS");
        batches.saveAndFlush(batch);
        for (CollectTask task : tasks.findByBatchIdOrderByIdAsc(batch.getId())) {
            task.setStatus("SUCCESS");
            task.setArchivedComments(12);
            task.setArchivedProducts(1);
            tasks.saveAndFlush(task);
        }

        CrawlSchedule archived = scheduleService.list().stream()
                .filter(s -> s.getId().equals(plan.getId())).findFirst().orElseThrow();
        assertEquals("SUBMITTED", archived.getLastTriggerStatus(), "「批次已提交」不因归档完成而变化");
        assertEquals("ARCHIVED", archived.getArchiveStatus());
        assertEquals(12, archived.getArchivedComments());
        assertEquals(1, archived.getArchivedProducts());
    }

    @Test
    void statusSeparatesEnabledPlanFromSchedulerHeartbeat() {
        Long channelId = channel("京东");
        product("9307", channelId, 11L);
        plan("状态计划", "京东", 11L, "DAILY", "08:00");

        CollectScheduleStatus status = statusService.status();
        assertEquals("Asia/Shanghai", status.zone());
        assertTrue(status.v3Enabled());
        assertTrue(status.schedulerEnabled());
        assertTrue(status.schedulerBeanPresent(), "scheduler-enabled=true 时调度器组件应装配");
        assertTrue(status.effective());
        assertFalse(status.running(), "还没扫过一轮，不能声称在跑");
        assertTrue(status.reason().contains("首轮扫描"), status.reason());
        assertEquals(1, status.planCount());
        assertEquals(1, status.enabledPlanCount());
        assertEquals("demo", status.platformSources().get("京东"));
        assertTrue(status.sources().contains("demo"));
    }

    // ------------------------------------------------------------------ 工具

    private CrawlSchedule plan(String name, String platform, Long categoryId, String type, String runAt) {
        CrawlSchedule s = new CrawlSchedule();
        s.setName(name);
        s.setPlatform(platform);
        s.setCategoryIds(new ArrayList<>(List.of(categoryId)));
        s.setTargetType("CATEGORY");
        s.setTargetId(categoryId);
        s.setTargetName("测试品类");
        s.setScheduleType(type);
        s.setRunAt(runAt);
        s.setWeekday(1);
        s.setMaxPages(1);
        s.setMaxComments(20);
        s.setEnabled(true);
        return scheduleService.save(s);
    }

    private void makeDue(Long scheduleId, LocalDateTime due) {
        CrawlSchedule s = schedules.findById(scheduleId).orElseThrow();
        s.setNextRunTime(due);
        schedules.saveAndFlush(s);
    }

    private Long channel(String name) {
        Channel c = new Channel();
        c.setName(name);
        c.setCode(name);
        return channels.saveAndFlush(c).getId();
    }

    private Long product(String sku, Long channelId, Long categoryId) {
        Product p = new Product();
        p.setSku(sku);
        p.setTitle("测试商品 " + sku);
        p.setExternalSkuId(sku);
        p.setChannelId(channelId);
        p.setCategoryId(categoryId);
        p.setCreatedAt(LocalDateTime.now());
        return products.saveAndFlush(p).getId();
    }
}
