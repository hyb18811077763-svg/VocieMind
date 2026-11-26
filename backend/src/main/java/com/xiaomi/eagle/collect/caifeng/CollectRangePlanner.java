package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.source.CollectSourceResolver;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 共用范围规划：手动与定时提交都走这里。
 *
 * <p>一次提交 = 若干「平台 + 商品 + 采集类型 + 日期区间」。区间按 Asia/Shanghai 转成左闭右开，
 * 逐日看覆盖记录：没采过的建任务，采过的一律跳过并说明原因。跳过成功、排队、执行中、
 * 待补偿这四类日期，是「重复触发调度不会重复生成任务」的全部依据。
 *
 * <p>事务边界：锁水位 → 算缺口 → 建批次/任务/首批事件 → 写覆盖记录，全部一个事务。
 * 半途失败回滚，不会留下「任务建了但没覆盖记录」的半成品。
 */
@Service
@RequiredArgsConstructor
public class CollectRangePlanner {

    private static final List<String> TASK_TYPES = List.of("PRODUCT", "COMMENT");

    private final CollectV3Properties properties;
    private final CollectSourceResolver sourceResolver;
    private final ProductRepository products;
    private final CollectCoverageRepository coverages;
    private final CollectWatermarkRepository watermarks;
    private final CollectBatchService batchService;
    private final CollectBatchAggregator aggregator;
    private final CollectWatermarkService watermarkService;
    private final PlatformTransactionManager transactionManager;

    /** 范围键：平台|商品|采集类型。商品用 dim_product.id（MySQL 维表的稳定标识），不用标题。 */
    public static String scopeKey(String platform, Long productId, String taskType) {
        return platform.trim().toUpperCase() + "|" + productId + "|" + taskType.trim().toUpperCase();
    }

    public CollectBatchDtos.PlanResponse plan(CollectBatchDtos.PlanRequest request, String triggerType,
                                              String triggerKey) {
        if (request == null || request.ranges() == null || request.ranges().isEmpty()) {
            throw new BusinessException("ranges 不能为空：至少要给一个平台/商品/采集类型/日期区间");
        }
        if (request.ranges().size() > properties.getMaxTasksPerBatch()) {
            throw new BusinessException("单次规划最多 " + properties.getMaxTasksPerBatch() + " 个范围");
        }
        List<ResolvedRange> ranges = new ArrayList<>();
        for (CollectBatchDtos.PlanRange r : request.ranges()) {
            ranges.add(resolve(r));
        }

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Planning result = tx.execute(status -> doPlan(ranges, triggerType, triggerKey, request.remark()));
        // 汇总放在事务提交之后：REQUIRES_NEW 的汇总要看得见刚写入的任务
        if (result != null && result.batchId() != null) {
            aggregator.refresh(result.batchId());
        }
        return result == null ? new CollectBatchDtos.PlanResponse(null, null, List.of(), List.of(),
                "没有新增任务") : result.response();
    }

    private Planning doPlan(List<ResolvedRange> ranges, String triggerType, String triggerKey, String remark) {
        List<CollectBatchDtos.SkippedDay> skipped = new ArrayList<>();
        List<CollectBatchDtos.PlannedTask> created = new ArrayList<>();
        List<CollectBatchService.PlannedTaskSpec> specs = new ArrayList<>();
        Map<String, String> specKeyByClientKey = new LinkedHashMap<>();

        // 按范围键排序后逐个加锁：多范围提交时避免两个请求交叉持锁死等
        ranges.sort(Comparator.comparing(ResolvedRange::scopeKey));
        for (ResolvedRange range : ranges) {
            ensureWatermark(range);
            // 锁住水位行：同范围的规划串行，后到的那个看到的必然是前一个已写入的覆盖记录
            CollectWatermark locked = lockWatermark(range.scopeKey());
            if (locked == null) {
                throw new IllegalStateException("水位行丢失: " + range.scopeKey());
            }

            List<CollectCoverage> existing = coverages.findByScopeKeyAndBizDateBetweenOrderByBizDateAsc(
                    range.scopeKey(), range.start().minusDays(1), range.end());
            Map<LocalDate, CollectCoverage> byDate = new LinkedHashMap<>();
            existing.forEach(c -> byDate.put(c.getBizDate(), c));

            for (LocalDate day = range.start(); day.isBefore(range.end()); day = day.plusDays(1)) {
                CollectCoverage cover = byDate.get(day);
                if (cover != null) {
                    skipped.add(new CollectBatchDtos.SkippedDay(range.scopeKey(), day.toString(),
                            skipReason(cover)));
                    continue;
                }
                String clientKey = "p" + range.productId() + "-" + range.taskType().toLowerCase() + "-" + day;
                specs.add(new CollectBatchService.PlannedTaskSpec(clientKey, range.taskType(),
                        range.source().code(), range.source().version(),
                        sourceResolver.buildTarget(range.source(), range.sku(), day),
                        range.maxItems(), range.productId(),
                        range.productTitle(), range.scopeKey(), day));
                specKeyByClientKey.put(clientKey, range.scopeKey());
            }
        }

        if (specs.isEmpty()) {
            return new Planning(null, new CollectBatchDtos.PlanResponse(null, null, List.of(), skipped,
                    "没有新增任务：所选日期都已覆盖或已在队列中（成功 "
                            + skipped.size() + " 天，原因见 skipped）"));
        }

        // 批次上的 trigger_key 有唯一约束（手工提交用它做幂等）。规划的幂等由覆盖表保证，
        // 所以这里每次生成新键，避免「第二次规划补另一段日期」被批次唯一键挡住。
        String uniqueTriggerKey = (triggerKey == null || triggerKey.isBlank() ? "plan" : triggerKey)
                + "-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        CollectBatchDtos.SubmitBatchResponse submit = batchService.createPlannedBatchInTransaction(
                triggerType, uniqueTriggerKey, remark, specs);

        LocalDateTime now = LocalDateTime.now();
        for (CollectBatchService.PlannedTaskSpec spec : specs) {
            Long taskId = submit.taskIds().get(spec.clientKey());
            CollectCoverage cover = new CollectCoverage();
            cover.setScopeKey(spec.scopeKey());
            cover.setPlatform(platformOf(spec.scopeKey()));
            cover.setProductId(spec.productId());
            cover.setTaskType(spec.taskType());
            cover.setBizDate(spec.bizDate());
            cover.setTaskId(taskId);
            cover.setBatchId(submit.batchId());
            cover.setStatus(CollectCoverage.PLANNED);
            cover.setPlannedAt(now);
            coverages.save(cover);
            created.add(new CollectBatchDtos.PlannedTask(spec.scopeKey(), spec.bizDate().toString(),
                    taskId, spec.clientKey()));
        }
        String message = "已受理 " + created.size() + " 个任务"
                + (skipped.isEmpty() ? "" : "，跳过 " + skipped.size() + " 天");
        return new Planning(submit.batchId(), new CollectBatchDtos.PlanResponse(submit.batchId(),
                submit.batchNo(), created, skipped, message));
    }

    private static String platformOf(String scopeKey) {
        return scopeKey.substring(0, scopeKey.indexOf('|'));
    }

    private static String skipReason(CollectCoverage cover) {
        return switch (cover.getStatus()) {
            case CollectCoverage.COMPLETE -> "已成功覆盖（" + cover.getBizDate() + "，归档核对通过）";
            case CollectCoverage.COMPLETE_EMPTY -> "已成功覆盖（当日零记录，有归档证据）";
            case CollectCoverage.GAP -> "上次采集失败，待人工补偿";
            default -> "已排队或执行中（任务 " + cover.getTaskId() + "）";
        };
    }

    /**
     * 首次规划某范围时建水位行。
     *
     * <p>建行必须走独立事务（{@link CollectWatermarkService#ensureWatermark}）：并发下两个请求
     * 都会判断「还没有」，撞唯一键的那个如果在本事务里吞异常，整个事务会被标成只能回滚。
     * 独立事务撞键就整笔回滚，外层继续走「行已存在」的分支，语义干净。
     */
    private void ensureWatermark(ResolvedRange range) {
        try {
            watermarkService.ensureWatermark(range.scopeKey(), range.platform(), range.productId(),
                    range.taskType(), properties.watermarkBase());
        } catch (org.springframework.dao.DataIntegrityViolationException race) {
            // 另一个请求刚建好：正常竞争
        }
    }

    /**
     * 锁住水位行；并发建行的瞬间可能还读不到，短暂重试几次。
     *
     * <p>重试上限 2 秒足够：冲突方只需提交一个 INSERT。真的读不到就是数据坏了，让调用方报错。
     */
    private CollectWatermark lockWatermark(String scopeKey) {
        for (int i = 0; i < 20; i++) {
            var locked = watermarks.lockByScopeKey(scopeKey);
            if (locked.isPresent()) {
                return locked.get();
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    public List<CollectBatchDtos.WatermarkView> watermarks() {
        return watermarks.findAllByOrderByIdAsc().stream()
                .map(w -> new CollectBatchDtos.WatermarkView(w.getScopeKey(), w.getPlatform(),
                        w.getProductId(), w.getTaskType(), w.getWatermarkDate(), w.getUpdatedAt()))
                .toList();
    }

    private ResolvedRange resolve(CollectBatchDtos.PlanRange r) {
        if (r.platform() == null || r.platform().isBlank()) {
            throw new BusinessException("platform 不能为空");
        }
        if (r.productId() == null) {
            throw new BusinessException("productId 不能为空：商品必须指向 dim_product 的稳定标识");
        }
        Product product = products.findById(r.productId())
                .orElseThrow(() -> new BusinessException("商品不存在: " + r.productId()));
        String taskType = r.taskType() == null || r.taskType().isBlank()
                ? "COMMENT" : r.taskType().trim().toUpperCase();
        if (!TASK_TYPES.contains(taskType)) {
            throw new BusinessException("taskType 只支持 PRODUCT / COMMENT: " + taskType);
        }
        if (r.startDate() == null || r.endDate() == null) {
            throw new BusinessException("startDate / endDate 不能为空");
        }
        if (!r.endDate().isAfter(r.startDate())) {
            throw new BusinessException("日期区间必须左闭右开且非空：endDate 必须晚于 startDate");
        }
        if (r.startDate().isBefore(LocalDate.of(2000, 1, 1)) || r.endDate().isAfter(LocalDate.now().plusDays(1))) {
            throw new BusinessException("日期区间超出允许范围");
        }
        // 来源解析只有一份：数据库来源优先，其次配置映射；解析不到就报出具体原因，
        // 绝不退回默认来源——那会让「平台选错了」看起来像采集成功。
        String platform = r.platform().trim().toUpperCase();
        CollectSourceResolver.ResolvedSource source = r.source() == null || r.source().isBlank()
                ? sourceResolver.resolveForPlatform(platform)
                : sourceResolver.byCode(r.source().trim());
        if (source == null) {
            throw new BusinessException(r.source() == null || r.source().isBlank()
                    ? sourceResolver.issueForPlatform(platform)
                    : "未配置的数据来源: " + r.source());
        }
        int maxItems = r.maxItems() == null ? 50 : r.maxItems();
        if (maxItems < 1 || maxItems > properties.getMaxItemsLimit()) {
            throw new BusinessException("maxItems 必须在 1~" + properties.getMaxItemsLimit() + " 之间");
        }
        String sku = product.getExternalSkuId() != null && !product.getExternalSkuId().isBlank()
                ? product.getExternalSkuId() : product.getSku();
        return new ResolvedRange(platform, product.getId(), product.getTitle(), sku,
                taskType, r.startDate(), r.endDate(), source, maxItems,
                scopeKey(r.platform(), product.getId(), taskType));
    }

    /** 解析后的范围；目标地址按天由 {@link CollectSourceResolver#buildTarget} 生成。 */
    private record ResolvedRange(String platform, Long productId, String productTitle, String sku,
                                 String taskType, LocalDate start, LocalDate end,
                                 CollectSourceResolver.ResolvedSource source,
                                 int maxItems, String scopeKey) {
    }

    private record Planning(Long batchId, CollectBatchDtos.PlanResponse response) {
    }
}
