package com.xiaomi.eagle.collect.caifeng;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 批次接口的入参与回显模型。
 *
 * <p>入参用 {@code clientKey} 表达任务间依赖，服务端校验时把它翻译成真实任务 ID；
 * 出参把 clientKey→taskId 一并返回，方便调用方核对。
 */
public final class CollectBatchDtos {

    private CollectBatchDtos() {
    }

    /** 提交批次。 */
    public record SubmitBatchRequest(String triggerType,
                                     String remark,
                                     List<SubmitTask> tasks) {
    }

    /** 单个任务。{@code dependsOn} 指向同批次内的 clientKey。 */
    public record SubmitTask(String clientKey,
                             String taskType,
                             String source,
                             String target,
                             Integer maxItems,
                             Long productId,
                             String productTitle,
                             String dependsOn) {
    }

    /** 提交回执：只返回批次 ID，不等待采集结果。 */
    public record SubmitBatchResponse(Long batchId,
                                      String batchNo,
                                      String status,
                                      Map<String, Long> taskIds) {
    }

    /** 批次视图。 */
    public record BatchView(Long id,
                            String batchNo,
                            String triggerType,
                            String triggerKey,
                            String status,
                            int totalTasks,
                            int successTasks,
                            int failedTasks,
                            int pendingTasks,
                            String remark,
                            String message,
                            LocalDateTime createdAt,
                            LocalDateTime finishedAt,
                            List<TaskView> tasks) {
    }

    /** 任务视图。 */
    public record TaskView(Long id,
                           String taskNo,
                           String clientKey,
                           String taskType,
                           String source,
                           String target,
                           Long productId,
                           Long dependsOnTaskId,
                           int maxItems,
                           String status,
                           int attempt,
                           String eventId,
                           String errorCode,
                           String errorMessage,
                           String resultKey,
                           int archivedComments,
                           int archivedProducts,
                           String scopeKey,
                           LocalDate bizDate,
                           int executionVersion,
                           LocalDateTime dispatchedAt,
                           LocalDateTime startedAt,
                           LocalDateTime finishedAt) {
    }

    // ---------------------------------------------------------------- 范围规划（连续水位）

    /**
     * 一个采集范围：平台 + 商品 + 采集类型 + 日期区间。
     *
     * <p>日期是「页面输入的业务日区间」，服务端按 Asia/Shanghai 转成左闭右开
     * {@code [startDate, endDate)}；同一区间重复提交只补缺口，不重复建任务。
     */
    public record PlanRange(String platform,
                            Long productId,
                            String taskType,
                            LocalDate startDate,
                            LocalDate endDate,
                            String source,
                            Integer maxItems) {
    }

    public record PlanRequest(String remark, List<PlanRange> ranges) {
    }

    /** 已创建的任务：范围 + 业务日 + 任务 ID。 */
    public record PlannedTask(String scopeKey, String bizDate, Long taskId, String clientKey) {
    }

    /** 被跳过的日期及原因（已成功覆盖 / 排队执行中 / 失败待补偿）。 */
    public record SkippedDay(String scopeKey, String bizDate, String reason) {
    }

    /** 规划回执；全跳过时 batchId 为空，message 说明原因。 */
    public record PlanResponse(Long batchId,
                               String batchNo,
                               List<PlannedTask> created,
                               List<SkippedDay> skipped,
                               String message) {
    }

    /** 水位视图。 */
    public record WatermarkView(String scopeKey, String platform, Long productId, String taskType,
                                LocalDate watermarkDate, LocalDateTime updatedAt) {
    }

    // ---------------------------------------------------------------- 人工补偿

    /** 提交补偿：必须带上调用方看到的版本，防止两个人同时补出两轮。 */
    public record CompensateRequest(Integer expectedExecutionVersion, String reason) {
    }

    public record CompensateResponse(Long batchId, Long taskId, int executionVersion, String status, String message) {
    }

    /** 补偿审计条目：谁、什么时候、为什么、从哪个版本到哪个版本。 */
    public record AuditEntry(String kind, String detail, String actor, LocalDateTime createdAt) {
    }

    /** 待补偿任务视图。 */
    public record CompensationView(Long taskId,
                                   Long batchId,
                                   String taskNo,
                                   String scopeKey,
                                   String platform,
                                   Long productId,
                                   String taskType,
                                   LocalDate bizDate,
                                   String status,
                                   int executionVersion,
                                   int attempt,
                                   String errorCode,
                                   String errorMessage,
                                   LocalDateTime finishedAt,
                                   List<AuditEntry> history) {
    }

    /** 批次列表项（不含子任务明细）。 */
    public record BatchSummary(Long id,
                               String batchNo,
                               String triggerType,
                               String status,
                               int totalTasks,
                               int successTasks,
                               int failedTasks,
                               LocalDateTime createdAt,
                               LocalDateTime finishedAt) {
    }
}
