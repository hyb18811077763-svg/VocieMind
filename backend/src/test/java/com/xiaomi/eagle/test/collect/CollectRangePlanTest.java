package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.CollectArchive;
import com.xiaomi.eagle.collect.caifeng.CollectArchiveRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchDtos;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectCoverage;
import com.xiaomi.eagle.collect.caifeng.CollectCoverageRepository;
import com.xiaomi.eagle.collect.caifeng.CollectOutboxRepository;
import com.xiaomi.eagle.collect.caifeng.CollectRangePlanner;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.caifeng.CollectWatermark;
import com.xiaomi.eagle.collect.caifeng.CollectWatermarkRepository;
import com.xiaomi.eagle.collect.caifeng.CollectWatermarkService;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.ProductRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务一验收：连续水位与共用范围规划。
 *
 * <p>核心断言是「同一天只会有一条任务」：重复提交、重叠窗口、并发提交、不同商品隔离，
 * 都归结到覆盖表唯一键 + 水位行锁这一条链路上。水位只有连续完整覆盖才前进，
 * 中间断一天就停住——这是缺口补齐后自动前进的前提。
 */
@SpringBootTest(properties = {
        "eagle.collect.v3.enabled=true",
        "eagle.collect.v3.rocketmq.consumers-enabled=false",
        "eagle.collect.v3.outbox.dispatch-interval-ms=3600000",
        "eagle.collect.v3.employee.result-dispatch-interval-ms=3600000",
        "eagle.collect.v3.hive.enabled=false",
        "eagle.collect.v3.scheduler-enabled=false",
        "eagle.collect.v3.watermark-base-date=2026-11-22",
        "eagle.collect.v3.sources.demo-daily.source=HTTP",
        "eagle.collect.v3.sources.demo-daily.base-url=http://127.0.0.1:8080/api/collect/demo-source/reviews",
        "eagle.collect.v3.sources.demo-daily.target-template=http://127.0.0.1:8080/api/collect/demo-source/reviews?sku={sku}&date={date}&mode=auto",
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:collect_plan;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
class CollectRangePlanTest {

    private static final LocalDate D22 = LocalDate.of(2026, 11, 22);

    @Autowired
    private CollectRangePlanner planner;
    @Autowired
    private CollectWatermarkService watermarkService;
    @Autowired
    private ProductRepository products;
    @Autowired
    private CollectTaskRepository tasks;
    @Autowired
    private CollectBatchRepository batches;
    @Autowired
    private CollectCoverageRepository coverages;
    @Autowired
    private CollectWatermarkRepository watermarks;
    @Autowired
    private CollectOutboxRepository outbox;
    @Autowired
    private CollectArchiveRepository archives;

    @AfterEach
    void clean() {
        outbox.deleteAll();
        archives.deleteAll();
        coverages.deleteAll();
        watermarks.deleteAll();
        tasks.deleteAll();
        batches.deleteAll();
        products.deleteAll();
    }

    @Test
    void planCreatesOneTaskPerMissingDayAndRepeatsAreSkipped() {
        Long productId = product("9101");
        LocalDate end = D22.plusDays(4);

        CollectBatchDtos.PlanResponse first = planner.plan(
                new CollectBatchDtos.PlanRequest("首次采集", List.of(range(productId, D22, end))), "MANUAL", "tester");
        assertEquals(4, first.created().size(), "22/23/24/25 四天各一条任务");
        assertNotNull(first.batchId());
        assertTrue(first.message().contains("已受理 4 个任务"));
        assertEquals(4, tasks.findByBatchIdOrderByIdAsc(first.batchId()).size());
        // 目标地址按天填 {date}
        assertTrue(tasks.findByBatchIdOrderByIdAsc(first.batchId()).stream()
                .allMatch(t -> t.getTarget().contains("date=") && t.getExecutionVersion() == 1));

        CollectBatchDtos.PlanResponse again = planner.plan(
                new CollectBatchDtos.PlanRequest("重复触发", List.of(range(productId, D22, end))), "MANUAL", "tester");
        assertEquals(0, again.created().size(), "同区间重复提交不得重复建任务");
        assertNull(again.batchId(), "全跳过时不建空批次");
        assertEquals(4, again.skipped().size());
        assertTrue(again.skipped().stream().allMatch(s -> s.reason().contains("已排队或执行中")));
        assertEquals(4, coverages.count(), "覆盖记录仍然是四天，没有多出来");
    }

    @Test
    void overlappingWindowsOnlyFillTheGap() {
        Long productId = product("9102");
        planner.plan(new CollectBatchDtos.PlanRequest(null, List.of(range(productId, D22, D22.plusDays(2)))),
                "MANUAL", "tester");
        // 22、23 已覆盖，24 是新增
        CollectBatchDtos.PlanResponse second = planner.plan(
                new CollectBatchDtos.PlanRequest(null, List.of(range(productId, D22, D22.plusDays(3)))),
                "MANUAL", "tester");
        assertEquals(1, second.created().size());
        assertEquals("2026-11-24", second.created().get(0).bizDate());
        assertEquals(2, second.skipped().size());
    }

    @Test
    void concurrentPlansCreateExactlyOneTaskPerDay() throws Exception {
        Long productId = product("9103");
        LocalDate end = D22.plusDays(3);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    planner.plan(new CollectBatchDtos.PlanRequest(null, List.of(range(productId, D22, end))),
                            "MANUAL", "tester-" + Thread.currentThread().getId());
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw new AssertionError("并发规划不应抛异常（另一个请求应看到已覆盖并跳过）", failure.get());
        }
        assertEquals(3, coverages.count(), "三天各一行覆盖记录");
        assertEquals(3, tasks.count(), "三天各一条任务，不多不少");
    }

    @Test
    void differentProductsAreIsolated() {
        Long a = product("9104");
        Long b = product("9105");
        planner.plan(new CollectBatchDtos.PlanRequest(null, List.of(range(a, D22, D22.plusDays(1)))), "MANUAL", "t");
        CollectBatchDtos.PlanResponse other = planner.plan(
                new CollectBatchDtos.PlanRequest(null, List.of(range(b, D22, D22.plusDays(1)))), "MANUAL", "t");
        assertEquals(1, other.created().size(), "另一个商品同一天是独立范围，要建任务");
        assertEquals(2, coverages.count());
        assertEquals(2, watermarks.count(), "两个范围各有自己的水位");
    }

    @Test
    void watermarkStopsAtGapAndJumpsAfterGapFilled() {
        Long productId = product("9106");
        planner.plan(new CollectBatchDtos.PlanRequest(null, List.of(range(productId, D22, D22.plusDays(4)))),
                "MANUAL", "t");
        String scope = CollectRangePlanner.scopeKey("JD", productId, "COMMENT");
        assertEquals("2026-11-21", watermarks.findByScopeKey(scope).orElseThrow().getWatermarkDate().toString(),
                "初始水位是约定起点前一天");

        // 22 成功、23 失败、24/25 成功
        finish(scope, D22, true, 12);
        assertEquals("2026-11-22", watermark(scope));
        finish(scope, D22.plusDays(1), false, 0);
        assertEquals("2026-11-22", watermark(scope), "缺口当天水位不动");
        finish(scope, D22.plusDays(2), true, 12);
        finish(scope, D22.plusDays(3), true, 12);
        assertEquals("2026-11-22", watermark(scope), "24/25 成功也不能越过 23 这个缺口");

        // 补偿后 23 成功：水位一次跳到 25
        finish(scope, D22.plusDays(1), true, 12);
        assertEquals("2026-11-25", watermark(scope));
    }

    @Test
    void zeroRowsStillCountsAsCompleteCoverage() {
        Long productId = product("9107");
        planner.plan(new CollectBatchDtos.PlanRequest(null, List.of(range(productId, D22, D22.plusDays(1)))),
                "MANUAL", "t");
        String scope = CollectRangePlanner.scopeKey("JD", productId, "COMMENT");
        finish(scope, D22, true, 0);
        CollectCoverage cover = coverages.findByScopeKeyAndBizDate(scope, D22).orElseThrow();
        assertEquals(CollectCoverage.COMPLETE_EMPTY, cover.getStatus());
        assertEquals("2026-11-22", watermark(scope), "零记录但有归档证据，算完整覆盖");
    }

    @Test
    void historyBackfillOnlyTrustsVerifiedArchive() {
        Long productId = product("9108");
        planner.plan(new CollectBatchDtos.PlanRequest(null, List.of(range(productId, D22, D22.plusDays(1)))),
                "MANUAL", "t");
        String scope = CollectRangePlanner.scopeKey("JD", productId, "COMMENT");
        CollectTask task = tasks.findByScopeKeyAndBizDateOrderByIdAsc(scope, D22).get(0);
        // 任务显示成功，但没有归档证据：不能算覆盖
        task.setStatus("SUCCESS");
        task.setArchivedComments(12);
        tasks.saveAndFlush(task);
        coverages.deleteAll();
        assertEquals(0, watermarkService.rebuildFromEvidence(scope, D22, D22));

        CollectArchive archive = new CollectArchive();
        archive.setTaskId(task.getId());
        archive.setBatchId(task.getBatchId());
        archive.setResultKey("task-" + task.getId() + "-x");
        archive.setChunkIndex(1);
        archive.setChunkTotal(1);
        archive.setEventId("evt-archive");
        archive.setDt("2026-11-22");
        archive.setHiveBatchId(task.getBatchId());
        archive.setArchiveKey(task.getId() + ":task-" + task.getId() + "-x:1");
        archive.setExpectedComments(12);
        archive.setExpectedProducts(1);
        archive.setStatus("VERIFIED");
        archives.saveAndFlush(archive);

        assertEquals(1, watermarkService.rebuildFromEvidence(scope, D22, D22), "有 VERIFIED 归档才回填");
        assertEquals("2026-11-22", watermark(scope));
    }

    @Test
    void invalidRangeIsRejected() {
        Long productId = product("9109");
        assertDoesNotThrow(() -> planner.plan(new CollectBatchDtos.PlanRequest(null,
                List.of(range(productId, D22, D22.plusDays(1)))), "MANUAL", "t"));
        // 右开区间不能为空
        var ex = org.junit.jupiter.api.Assertions.assertThrows(com.xiaomi.eagle.common.BusinessException.class,
                () -> planner.plan(new CollectBatchDtos.PlanRequest(null,
                        List.of(range(productId, D22, D22))), "MANUAL", "t"));
        assertTrue(ex.getMessage().contains("左闭右开"));
    }

    // ------------------------------------------------------------------ 工具

    private CollectBatchDtos.PlanRange range(Long productId, LocalDate start, LocalDate end) {
        return new CollectBatchDtos.PlanRange("JD", productId, "COMMENT", start, end, "demo-daily", 20);
    }

    private Long product(String sku) {
        Product p = new Product();
        p.setSku(sku);
        p.setTitle("测试商品 " + sku);
        p.setExternalSkuId(sku);
        p.setCreatedAt(LocalDateTime.now());
        return products.saveAndFlush(p).getId();
    }

    private void finish(String scope, LocalDate day, boolean success, int comments) {
        CollectTask task = tasks.findByScopeKeyAndBizDateOrderByIdAsc(scope, day).get(0);
        watermarkService.onTaskFinished(task, success, comments, success ? null : "模拟失败");
    }

    private String watermark(String scope) {
        CollectWatermark wm = watermarks.findByScopeKey(scope).orElseThrow();
        return wm.getWatermarkDate().toString();
    }
}
