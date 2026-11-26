package com.xiaomi.eagle.service;

import com.xiaomi.eagle.collect.caifeng.CollectBatch;
import com.xiaomi.eagle.collect.caifeng.CollectBatchRepository;
import com.xiaomi.eagle.collect.caifeng.CollectBatchService;
import com.xiaomi.eagle.collect.caifeng.CollectTask;
import com.xiaomi.eagle.collect.caifeng.CollectTaskRepository;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.CrawlSchedule;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.CrawlScheduleRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 定时抓取配置服务 —— 采风任务的调度参数与触发。
 *
 * <p>三件事必须分清，界面上也要分开显示：
 * <ol>
 *   <li><b>计划已启用</b>：{@code enabled=true}，只是「愿意被调度」；</li>
 *   <li><b>批次已提交</b>：触发一次就产生一个批次，{@code lastBatchId} 记的是这一步；</li>
 *   <li><b>抓取并归档成功</b>：批次里的任务跑完且归档台账 VERIFIED，要读批次的汇总状态。</li>
 * </ol>
 * 时间一律按 Asia/Shanghai 计算与存放，和前端展示、分区口径保持一致。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CrawlScheduleService {

    private static final DateTimeFormatter MINUTE_KEY = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    private final CrawlScheduleRepository scheduleRepository;
    private final ProductRepository productRepository;
    private final CommentQueryBuilder queryBuilder;
    private final com.xiaomi.eagle.repository.ChannelRepository channels;
    /** V3 批次提交入口：开启后定时与手动都走「批次 → MQ → 员工」，不再同步执行。 */
    private final CollectBatchService collectBatchService;
    private final CollectV3Properties collectV3Properties;
    /** 来源解析与范围规划、试抓共用一份：计划页显示的来源必须就是要抓的那个。 */
    private final com.xiaomi.eagle.collect.source.CollectSourceResolver collectSourceResolver;
    private final CollectBatchRepository collectBatchRepository;
    private final CollectTaskRepository collectTaskRepository;

    // ------------------------------------------------------------ 查询

    @Transactional(readOnly = true)
    public List<CrawlSchedule> list() {
        List<CrawlSchedule> list = scheduleRepository.findAllByOrderByIdDesc();
        list.forEach(this::enrich);
        return list;
    }

    /**
     * 补齐只读回显字段：下次执行、频率、商品范围、数据源映射、最近批次与归档结果。
     *
     * <p>字段本身已有真实来源（nextRunTime / lastRunTime / 批次与任务），这里只做命名对齐
     * 与聚合，不新增第二份事实。
     */
    public CrawlSchedule enrich(CrawlSchedule s) {
        s.setNextRunAt(s.getNextRunTime());
        s.setCronExpr(cronExpr(s));
        s.setFrequencyText(frequencyText(s));
        s.setProductScope(productScope(s));
        var boundSource = collectSourceResolver.resolveForPlatform(s.getPlatform());
        s.setPlatformSource(boundSource == null ? null : boundSource.code());
        s.setPlatformSourceIssue(collectSourceResolver.issueForPlatform(s.getPlatform()));
        s.setLastTriggerAt(s.getLastRunTime());
        fillLastBatch(s);
        s.setManualRunBlockedReason(manualRunBlockedReason(s));
        return s;
    }

    // ------------------------------------------------------------ 维护

    /** 新增 / 修改配置。 */
    @Transactional
    public CrawlSchedule save(CrawlSchedule schedule) {
        validate(schedule);
        if (schedule.getId() == null) {
            schedule.setCreatedAt(LocalDateTime.now(CollectContracts.BUSINESS_ZONE));
            schedule.setRunCount(0);
            schedule.setEnabled(schedule.getEnabled() == null ? Boolean.TRUE : schedule.getEnabled());
            schedule.setLastRunTime(null);
            schedule.setLastMessage(null);
            schedule.setLastBatchId(null);
            schedule.setLastTriggerStatus(null);
        }
        if (schedule.getId() != null) {
            CrawlSchedule previous = get(schedule.getId());
            schedule.setCreatedAt(previous.getCreatedAt());
            schedule.setRunCount(previous.getRunCount());
            schedule.setLastRunTime(previous.getLastRunTime());
            schedule.setLastMessage(previous.getLastMessage());
            // 触发痕迹只由触发链路写，编辑配置不能把它清空
            schedule.setLastBatchId(previous.getLastBatchId());
            schedule.setLastTriggerStatus(previous.getLastTriggerStatus());
        }
        schedule.setNextRunTime(schedule.getEnabled() ? nextRun(schedule) : null);
        return enrich(scheduleRepository.save(schedule));
    }

    @Transactional
    public void delete(Long id) {
        scheduleRepository.deleteById(id);
    }

    /** 启用 / 停用。 */
    @Transactional
    public CrawlSchedule toggle(Long id, Boolean enabled) {
        CrawlSchedule s = get(id);
        s.setEnabled(enabled != null && enabled);
        s.setNextRunTime(s.getEnabled() ? nextRun(s) : null);
        return enrich(scheduleRepository.save(s));
    }

    // ------------------------------------------------------------ 触发

    /**
     * 立即试跑一次。
     *
     * <p>试跑<b>不改</b> nextRunTime：它是「现在额外跑一次」，不是把本轮计划提前消费掉；
     * 改它会让定时窗口整体后移，等于用一个手动动作推迟了本该发生的采集。
     *
     * <p>同一分钟重复点只提交一个批次（triggerKey = {@code trial:计划:分钟}），
     * 避免双击产生两个批次。
     */
    public String runNow(Long id) {
        CrawlSchedule s = get(id);
        requireDispatchable(s);
        List<Product> selected = resolveProducts(s);
        if (selected.isEmpty()) {
            throw new BusinessException("所选渠道、品类下没有已维护的商品，请调整选择");
        }
        String trialKey = "trial:" + s.getId() + ":"
                + LocalDateTime.now(CollectContracts.BUSINESS_ZONE).format(MINUTE_KEY);
        return runAsCollectBatch(s, selected, "MANUAL", trialKey, false);
    }

    /**
     * V3 执行入口：把一次计划执行翻译成一个批次提交。
     *
     * <p>提交即返回，不在这里等采集完成；进度看批次接口。定时触发带稳定
     * {@code triggerKey}，同一时间窗重复扫描只会命中同一个批次。
     *
     * @param advanceNextRun 是否顺延下次执行时间。只有定时触发才顺延；手动试跑不动它
     */
    private String runAsCollectBatch(CrawlSchedule s, List<Product> selected,
                                     String triggerType, String triggerKey, boolean advanceNextRun) {
        var source = requireSource(s);
        String sourceName = source.code();
        LocalDateTime now = LocalDateTime.now(CollectContracts.BUSINESS_ZONE);
        // {date} 填哪一天：定时 03:00 跑的是前一天的数据，手动试跑是「现在这一天」。
        // 来源模板不带 {date} 时这个值不参与拼接，填了也不影响目标地址。
        java.time.LocalDate bizDate = "SCHEDULE".equals(triggerType) ? now.toLocalDate().minusDays(1) : now.toLocalDate();

        // 同一时间窗已提交过：不重复建批次，只记一次「窗口已提交」
        CollectBatch existing = triggerKey == null ? null
                : collectBatchRepository.findByTriggerKey(triggerKey).orElse(null);
        if (existing != null) {
            String message = String.format("%s：本时间窗已提交过采集批次 %s（批次 ID %s），未重复创建",
                    triggerLabel(triggerType), existing.getBatchNo(), existing.getId());
            s.setLastTriggerStatus("DEDUPED");
            s.setLastBatchId(existing.getId());
            s.setLastRunTime(now);
            s.setLastMessage(message);
            if (advanceNextRun) {
                s.setNextRunTime(nextRun(s));
            }
            scheduleRepository.save(s);
            log.info("定时计划命中已提交批次，未重复创建: {} - {}", s.getName(), message);
            return message;
        }

        List<com.xiaomi.eagle.collect.caifeng.CollectBatchDtos.SubmitTask> tasks = new ArrayList<>();
        for (Product p : selected) {
            String target = collectSourceResolver.buildTarget(source, p.getSku() == null
                    ? String.valueOf(p.getId()) : p.getSku(), bizDate);
            tasks.add(new com.xiaomi.eagle.collect.caifeng.CollectBatchDtos.SubmitTask(
                    "p" + p.getId(),
                    s.getTaskType() == null ? "COMMENT" : s.getTaskType(),
                    sourceName, target, s.getMaxComments(), p.getId(), p.getTitle(), null));
        }
        var response = collectBatchService.submit(
                new com.xiaomi.eagle.collect.caifeng.CollectBatchDtos.SubmitBatchRequest(
                        triggerType, triggerLabel(triggerType) + " 定时计划 " + s.getName(), tasks),
                triggerType, triggerKey);
        String message = String.format("%s：已提交采集批次 %s（批次 ID %s，%d 个任务，来源 %s）",
                triggerLabel(triggerType), response.batchNo(), response.batchId(), tasks.size(), sourceName);
        s.setLastBatchId(response.batchId());
        s.setLastTriggerStatus("SUBMITTED");
        s.setLastRunTime(now);
        s.setLastMessage(message);
        s.setRunCount(s.getRunCount() == null ? 1 : s.getRunCount() + 1);
        if (advanceNextRun) {
            s.setNextRunTime(nextRun(s));
        }
        scheduleRepository.save(s);
        log.info("定时计划已提交批次: {} - {}", s.getName(), message);
        return message;
    }

    /**
     * 扫描到期的计划并各提交一个批次；只在 scheduler-enabled=true 时由调度器调用。
     *
     * <p>到期判断、触发键、顺延都按 Asia/Shanghai 的本地时间，和界面展示一致。
     *
     * @return 实际新提交的批次数（命中已有批次的不算）
     */
    @Transactional
    public int runDueSchedules() {
        if (!collectV3Properties.isEnabled() || !collectV3Properties.isSchedulerEnabled()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now(CollectContracts.BUSINESS_ZONE);
        int triggered = 0;
        for (CrawlSchedule s : scheduleRepository.findByEnabledTrue()) {
            if (s.getNextRunTime() == null || s.getNextRunTime().isAfter(now)) {
                continue;
            }
            LocalDateTime due = s.getNextRunTime();
            List<Product> selected = resolveProducts(s);
            if (selected.isEmpty()) {
                s.setLastTriggerStatus("SKIPPED_EMPTY");
                s.setLastRunTime(now);
                s.setLastMessage("到期（" + due + "）但所选范围没有已维护商品，未提交批次；下次执行时间已顺延");
                s.setNextRunTime(nextRun(s));
                scheduleRepository.save(s);
                continue;
            }
            String key = CollectBatchService.scheduleTriggerKey(s.getId(), due);
            try {
                runAsCollectBatch(s, selected, "SCHEDULE", key, true);
                if ("SUBMITTED".equals(s.getLastTriggerStatus())) {
                    triggered++;
                }
            } catch (Exception e) {
                log.error("计划触发批次失败: scheduleId={}", s.getId(), e);
                s.setLastTriggerStatus("FAILED");
                s.setLastRunTime(now);
                s.setLastMessage("触发失败: " + e.getMessage());
                scheduleRepository.save(s);
            }
        }
        return triggered;
    }

    // ------------------------------------------------------------ 展示字段

    /** 只读：最近批次的提交回执 + 归档汇总。 */
    private void fillLastBatch(CrawlSchedule s) {
        if (s.getLastBatchId() == null) {
            return;
        }
        CollectBatch batch = collectBatchRepository.findById(s.getLastBatchId()).orElse(null);
        if (batch == null) {
            s.setArchiveStatus("UNKNOWN");
            return;
        }
        s.setLastBatchNo(batch.getBatchNo());
        s.setLastBatchStatus(batch.getStatus());
        s.setLastBatchTriggerType(batch.getTriggerType());
        s.setLastBatchCreatedAt(batch.getCreatedAt());
        s.setArchiveFinishedAt(batch.getFinishedAt());

        List<CollectTask> tasks = collectTaskRepository.findByBatchIdOrderByIdAsc(batch.getId());
        int comments = 0;
        int products = 0;
        for (CollectTask t : tasks) {
            comments += t.getArchivedComments() == null ? 0 : t.getArchivedComments();
            products += t.getArchivedProducts() == null ? 0 : t.getArchivedProducts();
        }
        s.setArchivedComments(comments);
        s.setArchivedProducts(products);
        s.setArchiveStatus(archiveStatus(batch.getStatus()));
    }

    /** 批次状态 → 归档结果。批次 SUCCESS 本身就要求任务归档台账 VERIFIED。 */
    private static String archiveStatus(String batchStatus) {
        if (batchStatus == null) {
            return "NOT_STARTED";
        }
        return switch (batchStatus) {
            case "SUCCESS" -> "ARCHIVED";
            case "PARTIAL" -> "PARTIAL";
            case "FAILED", "BLOCKED" -> "FAILED";
            case "RUNNING" -> "IN_PROGRESS";
            default -> "NOT_STARTED";
        };
    }

    private String manualRunBlockedReason(CrawlSchedule s) {
        if (!collectV3Properties.isEnabled()) {
            return "采集层 V3 未启用（eagle.collect.v3.enabled=false），试跑不可用";
        }
        if (!collectV3Properties.isSchedulerEnabled()) {
            return "定时调度未开启（eagle.collect.v3.scheduler-enabled=false），试跑不可用";
        }
        if (!Boolean.TRUE.equals(s.getEnabled())) {
            return "计划已停用，先启用再试跑";
        }
        // 与真正提交时同一份解析：这里说「能跑」，执行时就不能因为来源只登记在数据库里而被拦下
        return collectSourceResolver.issueForPlatform(s.getPlatform());
    }

    private String productScope(CrawlSchedule s) {
        String name = s.getTargetName();
        boolean hasName = StringUtils.hasText(name);
        if ("SKU".equals(s.getTargetType()) && hasName) {
            return "商品：" + name;
        }
        if (s.getCategoryIds() != null && !s.getCategoryIds().isEmpty()) {
            String cats = hasName ? name : ("品类 " + s.getCategoryIds());
            // 名称里可能已经带了范围后缀（前端会拼），不再重复追加
            return cats.endsWith("全部商品）") || cats.endsWith("全部商品)") ? cats : cats + "（全部商品）";
        }
        if (hasName) {
            return "商品：" + name;
        }
        return "未设置范围";
    }

    /** 由周期推导 cron 表达式；只支持 HOURLY / DAILY / WEEKLY，不接受任意 cron 输入。 */
    public static String cronExpr(CrawlSchedule s) {
        LocalTime time = runTime(s);
        String type = s.getScheduleType() == null ? "DAILY" : s.getScheduleType();
        return switch (type) {
            case "HOURLY" -> String.format("0 %d * * * ?", time.getMinute());
            case "WEEKLY" -> String.format("0 %d %d ? * %d", time.getMinute(), time.getHour(),
                    s.getWeekday() == null ? 1 : s.getWeekday());
            default -> String.format("0 %d %d * * ?", time.getMinute(), time.getHour());
        };
    }

    /** 频率的中文描述（界面直接展示，不用前端再猜一遍规则）。 */
    public static String frequencyText(CrawlSchedule s) {
        LocalTime time = runTime(s);
        String type = s.getScheduleType() == null ? "DAILY" : s.getScheduleType();
        return switch (type) {
            case "HOURLY" -> String.format("每小时第 %d 分", time.getMinute());
            case "WEEKLY" -> String.format("每%s %s", weekdayText(s.getWeekday() == null ? 1 : s.getWeekday()),
                    time.toString());
            default -> "每天 " + time;
        };
    }

    private static String weekdayText(int weekday) {
        return switch (weekday) {
            case 1 -> "周一";
            case 2 -> "周二";
            case 3 -> "周三";
            case 4 -> "周四";
            case 5 -> "周五";
            case 6 -> "周六";
            default -> "周日";
        };
    }

    private static LocalTime runTime(CrawlSchedule s) {
        try {
            return LocalTime.parse(s.getRunAt() == null ? "03:00" : s.getRunAt());
        } catch (Exception e) {
            return LocalTime.of(3, 0);
        }
    }

    private static String triggerLabel(String triggerType) {
        return "MANUAL".equalsIgnoreCase(triggerType) ? "试跑" : "定时触发";
    }

    /** 计划使用的受控数据源：只认显式映射；没有映射就是配置错误，不退回 demo 源。 */
    /**
     * 计划绑定平台的来源。解析不到直接抛业务异常：这次提交必须停下并记原因，
     * 不能拿默认来源顶上——计划页写着「抓测试站」，实际抓了别处，是最难查的一类问题。
     */
    private com.xiaomi.eagle.collect.source.CollectSourceResolver.ResolvedSource requireSource(CrawlSchedule s) {
        var source = collectSourceResolver.resolveForPlatform(s.getPlatform());
        if (source == null) {
            throw new BusinessException(400, collectSourceResolver.issueForPlatform(s.getPlatform()));
        }
        return source;
    }

    // ------------------------------------------------------------ 内部

    private CrawlSchedule get(Long id) {
        return scheduleRepository.findById(id)
                .orElseThrow(() -> new BusinessException("定时抓取配置不存在: " + id));
    }

    /** 试跑前置条件：开关、数据源映射都要成立，且原因直接给出来，不靠前端猜。 */
    private void requireDispatchable(CrawlSchedule s) {
        String blocked = manualRunBlockedReason(s);
        if (blocked == null) {
            return;
        }
        if (!collectV3Properties.isEnabled()) {
            throw new BusinessException(400, "采集层 V3 未启用（eagle.collect.v3.enabled=false），无法提交采集批次");
        }
        if (!collectV3Properties.isSchedulerEnabled()) {
            throw new BusinessException(400,
                    "定时调度未开启（eagle.collect.v3.scheduler-enabled=false），试跑被禁用；请管理员开启后再试");
        }
        throw new BusinessException(400, blocked);
    }

    private void validate(CrawlSchedule s) {
        if (!StringUtils.hasText(s.getName())) {
            throw new BusinessException("任务名称不能为空");
        }
        if (!StringUtils.hasText(s.getPlatform())) {
            throw new BusinessException("目标平台不能为空");
        }
        boolean hasCategories = s.getCategoryIds() != null && !s.getCategoryIds().isEmpty();
        if (!hasCategories && s.getTargetId() == null) {
            throw new BusinessException("商品范围不能为空：请选择品类或商品");
        }
        if (hasCategories) {
            s.setTaskType("COMMENT");
            if (resolveProducts(s).isEmpty()) {
                throw new BusinessException("所选渠道、品类下没有匹配商品，或指定商品不在范围内");
            }
        }
        if (!StringUtils.hasText(s.getScheduleType())) {
            s.setScheduleType("DAILY");
        }
        String type = s.getScheduleType().toUpperCase();
        if (!List.of("HOURLY", "DAILY", "WEEKLY").contains(type)) {
            throw new BusinessException("调度周期只支持 HOURLY / DAILY / WEEKLY");
        }
        s.setScheduleType(type);
        if ("WEEKLY".equals(type) && (s.getWeekday() == null || s.getWeekday() < 1 || s.getWeekday() > 7)) {
            throw new BusinessException("按周执行时必须指定星期几（1=周一 … 7=周日）");
        }
        if (!StringUtils.hasText(s.getRunAt())) {
            s.setRunAt("03:00");
        }
        try {
            LocalTime.parse(s.getRunAt());
        } catch (Exception e) {
            throw new BusinessException("执行时刻格式应为 HH:mm，例如 03:00");
        }
        if (s.getMaxPages() == null || s.getMaxPages() < 1) {
            s.setMaxPages(10);
        }
        if (s.getMaxComments() == null || s.getMaxComments() < 1) {
            s.setMaxComments(200);
        }
        if (s.getRetryTimes() == null || s.getRetryTimes() < 0) {
            s.setRetryTimes(3);
        }
        if (s.getUseProxy() == null) {
            s.setUseProxy(true);
        }
        if (s.getAlertOnFail() == null) {
            s.setAlertOnFail(true);
        }
    }

    /** 按周期推算下次执行时间（Asia/Shanghai）。 */
    public static LocalDateTime nextRun(CrawlSchedule s) {
        LocalTime time = runTime(s);
        String type = s.getScheduleType() == null ? "DAILY" : s.getScheduleType();
        LocalDateTime now = LocalDateTime.now(CollectContracts.BUSINESS_ZONE);
        switch (type) {
            case "HOURLY": {
                LocalDateTime next = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusHours(1);
                return next.withMinute(time.getMinute()).withSecond(0).withNano(0);
            }
            case "WEEKLY": {
                int target = s.getWeekday() == null ? 1 : s.getWeekday();
                LocalDate d = now.toLocalDate();
                for (int i = 0; i < 8; i++) {
                    LocalDate cand = d.plusDays(i);
                    if (cand.getDayOfWeek().getValue() == target) {
                        LocalDateTime at = cand.atTime(time);
                        if (at.isAfter(now)) {
                            return at;
                        }
                    }
                }
                return d.plusWeeks(1).with(DayOfWeek.MONDAY).atTime(time);
            }
            case "DAILY":
            default: {
                LocalDateTime today = now.toLocalDate().atTime(time);
                return today.isAfter(now) ? today : today.plusDays(1);
            }
        }
    }

    /** 新配置按渠道与品类子树匹配全部商品；旧配置继续兼容。 */
    List<Product> resolveProducts(CrawlSchedule s) {
        List<Product> all = productRepository.findAll();
        if (s.getCategoryIds() != null && !s.getCategoryIds().isEmpty()) {
            java.util.Set<Long> cats = new java.util.HashSet<>();
            s.getCategoryIds().forEach(id -> cats.addAll(queryBuilder.resolveCategoryIds(id)));
            var channelIds = channels.findAll().stream().filter(c -> s.getPlatform().equals(c.getName()))
                    .map(c -> c.getId()).toList();
            return all.stream()
                    .filter(p -> channelIds.contains(p.getChannelId()) && cats.contains(p.getCategoryId()))
                    .filter(p -> !"SKU".equals(s.getTargetType())
                            || s.getTargetId() != null && s.getTargetId().equals(p.getId()))
                    .toList();
        }
        return all.stream().filter(p -> s.getTargetId() != null && switch (s.getTargetType() == null ? "SKU" : s.getTargetType()) {
            case "BRAND" -> s.getTargetId().equals(p.getBrandId());
            case "CATEGORY" -> queryBuilder.resolveCategoryIds(s.getTargetId()).contains(p.getCategoryId());
            default -> s.getTargetId().equals(p.getId());
        }).toList();
    }
}
