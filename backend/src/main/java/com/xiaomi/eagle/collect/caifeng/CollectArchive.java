package com.xiaomi.eagle.collect.caifeng;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 归档台账（老板侧）：一个 (taskId, resultKey, chunkIndex) 只允许一条。
 *
 * <p>它是 Hive 与 MySQL 两个提交边界之间的锚点：
 * <ol>
 *   <li>收到结果先写 PENDING 台账；</li>
 *   <li>写 Hive、校验可查；</li>
 *   <li>台账置 VERIFIED；</li>
 *   <li>最后回写任务与批次状态。</li>
 * </ol>
 * 如果第 4 步失败，消息重投时看到台账已 VERIFIED 就不再写 Hive，只补任务状态，
 * 保证「Hive 已写但 MySQL 回写失败」可恢复且不产生第二份归档。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_archive",
        uniqueConstraints = @UniqueConstraint(name = "uk_collect_archive_key",
                columnNames = {"task_id", "result_key", "chunk_index"}),
        indexes = @Index(name = "idx_collect_archive_task", columnList = "task_id"))
public class CollectArchive {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "batch_id", nullable = false)
    private Long batchId;

    /** 员工一次执行的结果标识（同一次执行的多个分片共用）。 */
    @Column(name = "result_key", nullable = false, length = 128)
    private String resultKey;

    @Column(name = "chunk_index", nullable = false)
    private Integer chunkIndex = 1;

    @Column(name = "chunk_total", nullable = false)
    private Integer chunkTotal = 1;

    /** 结果事件 ID，用于在 Hive 里按事件回查既有归档。 */
    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    /** Hive 分区：采集业务日（yyyy-MM-dd，北京时间）。 */
    @Column(name = "dt", nullable = false, length = 16)
    private String dt;

    /** Hive 分区：批次。 */
    @Column(name = "hive_batch_id", nullable = false)
    private Long hiveBatchId;

    @Column(name = "product_rows", nullable = false)
    private Integer productRows = 0;

    @Column(name = "comment_rows", nullable = false)
    private Integer commentRows = 0;

    /** PENDING（待写）/ CLAIMED（写入中，有租约）/ VERIFIED（已核对）/ FAILED（重试耗尽） */
    @Column(nullable = false, length = 16)
    private String status = "PENDING";

    /** 归档尝试次数，用于耗尽判断。 */
    @Column(nullable = false)
    private Integer attempts = 0;

    /**
     * 稳定归档键：{@code taskId:resultKey:chunkIndex}。
     *
     * <p>它同时是 Hive 的分区值：同一个键用 {@code INSERT OVERWRITE ... PARTITION(archive_key=...)}
     * 发布完整产物，重放只会覆盖自己那一份，不会追加出第二份。仅靠 MySQL 唯一索引挡不住
     * Hive 的追加写入，所以幂等必须落在写入方式上。
     */
    @Column(name = "archive_key", nullable = false, length = 200)
    private String archiveKey;

    /** 本归档单元应写入的评论条数与商品条数；写后按它核对，少一条都不算 VERIFIED。 */
    @Column(name = "expected_comments", nullable = false)
    private Integer expectedComments = 0;

    @Column(name = "expected_products", nullable = false)
    private Integer expectedProducts = 0;

    /**
     * 业务执行版本：这一行归档属于第几次业务执行。
     *
     * <p>补偿只认「当前版本」的归档证据；旧版本的迟到写入即使成功也只是历史，不能推进水位。
     */
    @Column(name = "execution_version", nullable = false)
    private Integer executionVersion = 1;

    /**
     * 载荷摘要（SHA-256，十六进制）。
     *
     * <p>同一个归档键收到不同内容时必须拒绝覆盖并留痕：先比对摘要，再进行写入或重放。
     */
    @Column(name = "payload_digest", length = 64)
    private String payloadDigest;

    /** 领取者标识（实例 + 线程）。并发投递只有抢到领取权的那一个能写 Hive。 */
    @Column(name = "claim_owner", length = 64)
    private String claimOwner;

    /** 领取租约到期时间；过期即可被其它消费者接管（旧请求可能仍在跑，靠确定性写入兜底）。 */
    @Column(name = "claim_expires_at")
    private LocalDateTime claimExpiresAt;

    @Column(name = "last_error", length = 1024)
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "archived_at")
    private LocalDateTime archivedAt;
}
