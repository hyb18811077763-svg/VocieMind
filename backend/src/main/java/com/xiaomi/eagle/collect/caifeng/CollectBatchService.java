package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectTargetResolver;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 批次提交（老板侧）。
 *
 * <p>提交做三件事，全部在同一个数据库事务里：校验 → 保存批次与任务 → 写首批可发送事件。
 * 任何一步失败都不留半截记录；提交只返回批次 ID，不等待采集结果。
 *
 * <p>定时与手动共用这里：定时触发带稳定 {@code triggerKey}（计划 + 时间窗起点），
 * 同一时间窗重复触发只会命中已存在的批次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectBatchService {

    private static final DateTimeFormatter BATCH_NO = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final Set<String> TERMINAL = Set.of("SUCCESS", "PARTIAL", "FAILED", "BLOCKED");

    private final CollectV3Properties properties;
    private final CollectBatchRepository batches;
    private final CollectTaskRepository tasks;
    private final CollectOutboxService outboxService;
    private final CollectTargetResolver targetResolver;
    private final ProductRepository products;
    private final CollectBatchAggregator aggregator;
    private final PlatformTransactionManager transactionManager;

    // ------------------------------------------------------------------ 提交

    /** 手动提交。 */
    public CollectBatchDtos.SubmitBatchResponse submit(CollectBatchDtos.SubmitBatchRequest request) {
        return submit(request, "MANUAL", null);
    }

    /**
     * 提交批次。
     *
     * @param triggerType MANUAL / SCHEDULE
     * @param triggerKey  定时触发的稳定键；手动传 null
     */
    public CollectBatchDtos.SubmitBatchResponse submit(CollectBatchDtos.SubmitBatchRequest request,
                                                       String triggerType,
                                                       String triggerKey) {
        if (!properties.isEnabled()) {
            throw new BusinessException(400, "采集层 V3 未启用（eagle.collect.v3.enabled=false），请由管理员在受控环境开启");
        }
        String type = triggerType == null ? "MANUAL" : triggerType.toUpperCase();
        if (!"MANUAL".equals(type) && !"SCHEDULE".equals(type)) {
            throw new BusinessException("triggerType 只支持 MANUAL / SCHEDULE");
        }
        if ("SCHEDULE".equals(type) && (triggerKey == null || triggerKey.isBlank())) {
            throw new BusinessException("定时触发必须提供稳定 triggerKey（计划 + 时间窗），避免重复建批次");
        }
        // 任何带 triggerKey 的提交都是幂等的：手动试跑用 trial:计划:分钟，重复点只命中同一个批次
        if (triggerKey != null && !triggerKey.isBlank()) {
            CollectBatch existing = batches.findByTriggerKey(triggerKey).orElse(null);
            if (existing != null) {
                log.info("批次已存在，跳过重复创建: triggerKey={} batchId={}", triggerKey, existing.getId());
                return responseOf(existing);
            }
        }

        List<PreparedTask> prepared = prepare(request);

        try {
            return persist(prepared, type, triggerKey, request == null ? null : request.remark());
        } catch (DataIntegrityViolationException e) {
            // 并发下同一时间窗被另一个实例抢先插入：读回已存在的批次，不重复建
            if (triggerKey != null) {
                CollectBatch existing = batches.findByTriggerKey(triggerKey).orElse(null);
                if (existing != null) {
                    return responseOf(existing);
                }
            }
            throw new BusinessException(409, "批次写入冲突（唯一键）: " + rootMessage(e));
        }
    }

    private CollectBatchDtos.SubmitBatchResponse persist(List<PreparedTask> prepared, String type,
                                                         String triggerKey, String remark) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        // 独立事务：被调度器/接口调进来时也不会挂在外层事务上，提交完就能被 Outbox 看到
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        CollectBatchDtos.SubmitBatchResponse response = tx.execute(status ->
                persistPreparedInTransaction(prepared, type, triggerKey, remark));
        // 汇总单独在事务提交之后跑：REQUIRES_NEW 里才看得到刚写入的任务
        if (response != null) {
            aggregator.refresh(response.batchId());
        }
        return response;
    }

    /**
     * 只建批次/任务/首批事件，不开事务——由调用方决定提交边界。
     *
     * <p>范围规划要「锁水位 → 算缺口 → 建任务 → 写覆盖记录」在同一个事务里，所以这里必须能被
     * 外层事务复用；否则覆盖记录和任务会分属两个提交边界，崩在中间就出现「任务建了但没覆盖记录」，
     * 下一次规划会把同一天再建一遍。
     */
    public CollectBatchDtos.SubmitBatchResponse persistPreparedInTransaction(List<PreparedTask> prepared,
                                                                            String type,
                                                                            String triggerKey,
                                                                            String remark) {
        {
            CollectBatch batch = new CollectBatch();
            batch.setBatchNo("CB" + LocalDateTime.now().format(BATCH_NO) + "-"
                    + UUID.randomUUID().toString().substring(0, 6));
            batch.setTriggerType(type);
            batch.setTriggerKey(triggerKey);
            batch.setStatus("PENDING");
            batch.setTotalTasks(prepared.size());
            batch.setSuccessTasks(0);
            batch.setFailedTasks(0);
            batch.setRemark(remark);
            batch.setCreatedAt(LocalDateTime.now());
            // 批次总截止：到点仍未终结的任务由老板侧对账收敛，避免批次永久 RUNNING
            batch.setDeadlineAt(LocalDateTime.now().plusSeconds(Math.max(properties.getTaskDeadlineSeconds(), 1)));
            batches.saveAndFlush(batch);

            // 先落任务（依赖关系用 clientKey 暂存），再回填 dependsOnTaskId
            Map<String, CollectTask> byKey = new LinkedHashMap<>();
            for (PreparedTask p : prepared) {
                CollectTask task = new CollectTask();
                task.setBatchId(batch.getId());
                task.setTaskNo("T" + batch.getId() + "-" + (byKey.size() + 1));
                task.setClientKey(p.clientKey());
                task.setTaskType(p.taskType());
                // source 存来源标识（如 demo / test-station），员工要拿它重新解析目标；归档的 source 用来源类型（HTTP）。
                // source_version 一起落库：配置改了以后，已排队任务仍能说清「当时用的是第几版地址」。
                task.setSource(p.sourceKey());
                task.setSourceVersion(p.sourceVersion());
                task.setTarget(p.target());
                task.setProductId(p.productId());
                task.setProductTitle(p.productTitle());
                task.setMaxItems(p.maxItems());
                task.setScopeKey(p.scopeKey());
                task.setBizDate(p.bizDate());
                task.setExecutionVersion(1);
                task.setStatus("PENDING");
                task.setAttempt(0);
                task.setCreatedAt(LocalDateTime.now());
                tasks.save(task);
                byKey.put(p.clientKey(), task);
            }
            for (PreparedTask p : prepared) {
                if (p.dependsOn() != null) {
                    CollectTask task = byKey.get(p.clientKey());
                    task.setDependsOnTaskId(byKey.get(p.dependsOn()).getId());
                    tasks.save(task);
                }
            }
            tasks.flush();

            // 首批：没有前置依赖的任务立刻生成派发事件
            for (PreparedTask p : prepared) {
                if (p.dependsOn() == null) {
                    CollectTask task = byKey.get(p.clientKey());
                    String eventId = outboxService.enqueue(task);
                    tasks.markDispatched(task.getId(), eventId, LocalDateTime.now());
                }
            }

            Map<String, Long> ids = new LinkedHashMap<>();
            byKey.forEach((key, task) -> ids.put(key, task.getId()));
            return new CollectBatchDtos.SubmitBatchResponse(batch.getId(), batch.getBatchNo(),
                    "PENDING", ids);
        }
    }

    /** 规划器用：把已经算好范围/业务日的任务草案建成一个批次（调用方负责事务）。 */
    public CollectBatchDtos.SubmitBatchResponse createPlannedBatchInTransaction(
            String type, String triggerKey, String remark, List<PlannedTaskSpec> specs) {
        List<PreparedTask> prepared = new ArrayList<>();
        for (PlannedTaskSpec s : specs) {
            prepared.add(new PreparedTask(s.clientKey(), s.taskType(), s.sourceKey(), null, s.sourceVersion(),
                    s.target(), s.maxItems(), s.productId(), s.productTitle(), null, s.scopeKey(), s.bizDate()));
        }
        return persistPreparedInTransaction(prepared, type, triggerKey, remark);
    }

    /** 规划器提交的任务草案（带范围与业务日）。 */
    public record PlannedTaskSpec(String clientKey, String taskType, String sourceKey, int sourceVersion,
                                  String target, int maxItems, Long productId, String productTitle,
                                  String scopeKey, java.time.LocalDate bizDate) {
    }

    // 后继任务的派发/阻断统一在 CollectTerminalService 里做（任务终态、后继事件、
    // 批次汇总必须同一个事务），这里不再保留第二份实现。

    // ------------------------------------------------------------------ 查询

    public CollectBatchDtos.BatchView view(Long batchId) {
        CollectBatch batch = batches.findById(batchId)
                .orElseThrow(() -> new BusinessException(404, "批次不存在: " + batchId));
        List<CollectTask> list = tasks.findByBatchIdOrderByIdAsc(batchId);
        int pending = (int) list.stream().filter(t -> !TERMINAL.contains(t.getStatus())).count();
        List<CollectBatchDtos.TaskView> views = list.stream().map(CollectBatchService::toView).toList();
        return new CollectBatchDtos.BatchView(batch.getId(), batch.getBatchNo(), batch.getTriggerType(),
                batch.getTriggerKey(), batch.getStatus(), batch.getTotalTasks(), batch.getSuccessTasks(),
                batch.getFailedTasks(), pending, batch.getRemark(), batch.getMessage(),
                batch.getCreatedAt(), batch.getFinishedAt(), views);
    }

    public Page<CollectBatchDtos.BatchSummary> page(int page, int size) {
        return batches.findAllByOrderByIdDesc()
                .stream()
                .skip((long) Math.max(page - 1, 0) * Math.min(Math.max(size, 1), 100))
                .limit(Math.min(Math.max(size, 1), 100))
                .map(b -> new CollectBatchDtos.BatchSummary(b.getId(), b.getBatchNo(), b.getTriggerType(),
                        b.getStatus(), b.getTotalTasks(), b.getSuccessTasks(), b.getFailedTasks(),
                        b.getCreatedAt(), b.getFinishedAt()))
                .collect(java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(),
                        list -> new org.springframework.data.domain.PageImpl<>(list,
                                PageRequest.of(Math.max(page - 1, 0), Math.min(Math.max(size, 1), 100)),
                                batches.count())));
    }

    public static CollectBatchDtos.TaskView toView(CollectTask t) {
        return new CollectBatchDtos.TaskView(t.getId(), t.getTaskNo(), t.getClientKey(), t.getTaskType(),
                t.getSource(), t.getTarget(), t.getProductId(), t.getDependsOnTaskId(),
                t.getMaxItems() == null ? 0 : t.getMaxItems(), t.getStatus(),
                t.getAttempt() == null ? 0 : t.getAttempt(), t.getEventId(), t.getErrorCode(),
                t.getErrorMessage(), t.getResultKey(),
                t.getArchivedComments() == null ? 0 : t.getArchivedComments(),
                t.getArchivedProducts() == null ? 0 : t.getArchivedProducts(),
                t.getScopeKey(), t.getBizDate(),
                t.getExecutionVersion() == null ? 1 : t.getExecutionVersion(),
                t.getDispatchedAt(), t.getStartedAt(), t.getFinishedAt());
    }

    private CollectBatchDtos.SubmitBatchResponse responseOf(CollectBatch batch) {
        Map<String, Long> ids = new LinkedHashMap<>();
        for (CollectTask t : tasks.findByBatchIdOrderByIdAsc(batch.getId())) {
            if (t.getClientKey() != null) {
                ids.put(t.getClientKey(), t.getId());
            }
        }
        return new CollectBatchDtos.SubmitBatchResponse(batch.getId(), batch.getBatchNo(), batch.getStatus(), ids);
    }

    // ------------------------------------------------------------------ 校验

    /** 建批次之前的全部校验：目标、条数、依赖关系与环。 */
    private List<PreparedTask> prepare(CollectBatchDtos.SubmitBatchRequest request) {
        if (request == null || request.tasks() == null || request.tasks().isEmpty()) {
            throw new BusinessException("批次至少需要一个任务");
        }
        int limit = Math.max(properties.getMaxTasksPerBatch(), 1);
        if (request.tasks().size() > limit) {
            throw new BusinessException("单批次任务数不能超过 " + limit);
        }
        List<PreparedTask> prepared = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        for (int i = 0; i < request.tasks().size(); i++) {
            CollectBatchDtos.SubmitTask t = request.tasks().get(i);
            if (t == null) {
                throw new BusinessException("第 " + (i + 1) + " 个任务为空");
            }
            String key = t.clientKey() == null || t.clientKey().isBlank() ? "t" + (i + 1) : t.clientKey().trim();
            if (!keys.add(key)) {
                throw new BusinessException("批次内 clientKey 重复: " + key);
            }
            String taskType = t.taskType() == null || t.taskType().isBlank() ? "COMMENT" : t.taskType().toUpperCase();
            if (!"PRODUCT".equals(taskType) && !"COMMENT".equals(taskType)) {
                throw new BusinessException("taskType 只支持 PRODUCT / COMMENT: " + taskType);
            }
            int maxItems = t.maxItems() == null ? 50 : t.maxItems();
            if (maxItems < 1 || maxItems > Math.max(properties.getMaxItemsLimit(), 1)) {
                throw new BusinessException("maxItems 必须在 1.." + properties.getMaxItemsLimit() + " 之间");
            }
            CollectTargetResolver.ResolvedTarget target;
            try {
                target = targetResolver.resolve(t.source(), t.target());
            } catch (IllegalArgumentException e) {
                throw new BusinessException("任务 " + key + " 的目标不合法: " + e.getMessage());
            }
            if (t.productId() != null && !products.existsById(t.productId())) {
                throw new BusinessException("任务 " + key + " 关联的商品不存在: " + t.productId());
            }
            prepared.add(new PreparedTask(key, taskType, t.source().trim(), target.sourceType(), 0, target.url(), maxItems,
                    t.productId(), t.productTitle(),
                    t.dependsOn() == null || t.dependsOn().isBlank() ? null : t.dependsOn().trim(),
                    null, null));
        }
        validateDependencies(prepared, keys);
        return prepared;
    }

    private void validateDependencies(List<PreparedTask> prepared, Set<String> keys) {
        Map<String, String> parent = new HashMap<>();
        for (PreparedTask p : prepared) {
            if (p.dependsOn() == null) {
                continue;
            }
            if (!keys.contains(p.dependsOn())) {
                throw new BusinessException("任务 " + p.clientKey() + " 依赖的任务不在本批次内: " + p.dependsOn());
            }
            if (p.dependsOn().equals(p.clientKey())) {
                throw new BusinessException("任务不能依赖自己: " + p.clientKey());
            }
            parent.put(p.clientKey(), p.dependsOn());
        }
        // 逐条向上溯源，走到重复节点就是环
        for (String key : parent.keySet()) {
            Set<String> seen = new HashSet<>();
            String cursor = key;
            while (cursor != null) {
                if (!seen.add(cursor)) {
                    throw new BusinessException("任务依赖存在循环: " + String.join(" → ", seen) + " → " + cursor);
                }
                cursor = parent.get(cursor);
            }
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable cursor = e;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor.getMessage();
    }

    /** 校验通过后的任务草案。 */
    private record PreparedTask(String clientKey, String taskType, String sourceKey, String sourceType,
                                int sourceVersion, String target,
                                int maxItems, Long productId, String productTitle, String dependsOn,
                                String scopeKey, java.time.LocalDate bizDate) {
    }

    /** 供定时调度复用：判断批次是否已终态。 */
    public boolean isTerminal(Long batchId) {
        return batches.findById(batchId).map(b -> TERMINAL.contains(b.getStatus())).orElse(true);
    }

    /**
     * 供调度记录的稳定键拼装使用。
     *
     * <p>键 = 计划 ID + 到期时间所在小时（{@code yyyyMMddHH}）。周期只支持 HOURLY / DAILY / WEEKLY，
     * 执行分钟固定，所以同一计划在同一小时内不会出现两个不同的到期时间：
     * 重复扫描、崩溃重启后重扫都命中同一个键，唯一索引保证只落一个批次。
     */
    public static String scheduleTriggerKey(Long scheduleId, LocalDateTime windowStart) {
        return "schedule:" + scheduleId + ":" + windowStart.format(DateTimeFormatter.ofPattern("yyyyMMddHH"));
    }
}
