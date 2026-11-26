package com.xiaomi.eagle.collect.contract;

/**
 * 任务消息（Topic {@code voicemind-crawl-task}）。
 *
 * <p>必填字段：{@code schemaVersion, eventId, batchId, taskId, taskType, source, target, maxItems}。
 * 消息里只放「外部目标」，内部标准商品 ID 单独放 {@code productId}，不给员工拿来源 ID 覆盖标准 SKU 的机会。
 *
 * @param schemaVersion 契约版本，当前固定 3
 * @param eventId       本次派发事件的唯一 ID，重复投递时用它做幂等判断
 * @param batchId       所属批次
 * @param taskId        子任务 ID
 * @param taskType      PRODUCT / COMMENT
 * @param source        受控数据源名（来自配置，不是任意 URL）
 * @param target        外部目标（完整 URL，含分页参数），由受控配置解析
 * @param maxItems      本次最多采集条数
 * @param dependsOnTaskId 前置任务 ID，无依赖时为 null
 * @param productId     可选的标准商品 ID（关联候选），不参与归档主键
 * @param productTitle  可选商品标题，仅供员工解析兜底
 * @param emittedAt     派发时间（ISO-8601，北京时间）
 * @param executionVersion 业务执行版本（第一次 1，每次人工补偿 +1）。旧消息没有该字段，按 1 兼容
 */
public record CollectTaskMessage(int schemaVersion,
                                 String eventId,
                                 long batchId,
                                 long taskId,
                                 String taskType,
                                 String source,
                                 String target,
                                 int maxItems,
                                 Long dependsOnTaskId,
                                 Long productId,
                                 String productTitle,
                                 String emittedAt,
                                 Integer executionVersion) {

    /**
     * 兼容期旧消息没有 executionVersion：按第 1 版处理。
     *
     * <p>不能写成 0 再在下游各处判断——0 会参与「版本比较」，一处漏判就会把旧消息当成新版本。
     * 在构造器里统一收敛成 1，下游只需要和任务当前版本比大小。
     */
    public CollectTaskMessage {
        if (executionVersion == null || executionVersion < 1) {
            executionVersion = 1;
        }
    }

    /** 升级前的调用方（含旧测试）没有版本参数：统一按第 1 版。 */
    public CollectTaskMessage(int schemaVersion, String eventId, long batchId, long taskId, String taskType,
                              String source, String target, int maxItems, Long dependsOnTaskId, Long productId,
                              String productTitle, String emittedAt) {
        this(schemaVersion, eventId, batchId, taskId, taskType, source, target, maxItems, dependsOnTaskId,
                productId, productTitle, emittedAt, 1);
    }
}
