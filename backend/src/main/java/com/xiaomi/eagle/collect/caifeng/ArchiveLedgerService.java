package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 归档台账：Hive 与 MySQL 之间的提交锚点。
 *
 * <p>固定顺序：建台账（PENDING）→ 领取（CLAIMED + 租约）→ 写 Hive → 按条数与明细 ID 核对 →
 * 台账 VERIFIED。核对不通过就不置 VERIFIED，任务也不会被回写成成功。
 *
 * <p>三条防线合起来才叫「每份结果只归档一次」：
 * <ol>
 *   <li>归档键 {@code taskId:resultKey:chunkIndex} + MySQL 唯一索引：同一份结果只有一行台账；</li>
 *   <li>领取 + 租约：同一个键同时只有一个执行者在写 Hive；</li>
 *   <li>Hive 侧按 archive_key 整分区覆盖：即便旧请求迟到或重放，也只覆盖同一份内容，
 *       不会追加出第二份——这一条是 MySQL 唯一索引做不到的。</li>
 * </ol>
 *
 * <p>同一个键收到不同内容、或分片定义前后不一致时拒绝覆盖：先比摘要，再决定写不写。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class ArchiveLedgerService {

    /** 归档结果：VERIFIED 表示可回写任务；BUSY 表示别的消费者正持有该键；WAITING 表示分片未齐。 */
    public enum State { VERIFIED, BUSY, WAITING }

    public record ArchiveOutcome(CollectArchive row, State state) {
    }

    private final CollectArchiveRepository archives;
    private final HiveArchiveService hive;
    private final CollectV3Properties properties;
    private final PlatformTransactionManager transactionManager;
    private final CollectAuditService audit;

    /**
     * 归档一个结果分片。
     *
     * @throws CollectArchiveException 永久冲突或重试耗尽
     */
    public ArchiveOutcome archive(CollectResultMessage msg, CollectTask task) {
        checkOwnership(msg, task);
        CollectArchive row = ensureLedger(msg, task);
        if ("VERIFIED".equals(row.getStatus())) {
            log.info("归档已核对，跳过 Hive 写入（重放补状态）: taskId={} key={}", msg.taskId(), row.getArchiveKey());
            return new ArchiveOutcome(row, State.VERIFIED);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expires = now.plusSeconds(Math.max(properties.getArchive().getClaimSeconds(), 10));
        String owner = ownerTag();
        if (archives.claim(row.getId(), owner, expires, now) == 0) {
            CollectArchive current = archives.findById(row.getId()).orElse(row);
            if ("VERIFIED".equals(current.getStatus())) {
                return new ArchiveOutcome(current, State.VERIFIED);
            }
            log.info("归档键正被其它执行者持有: taskId={} key={} owner={}",
                    msg.taskId(), row.getArchiveKey(), current.getClaimOwner());
            return new ArchiveOutcome(current, State.BUSY);
        }
        try {
            writeAndVerify(msg, row);
            archives.markVerified(row.getId(), expectedComments(msg), expectedProducts(msg), LocalDateTime.now());
            CollectArchive verified = archives.findById(row.getId()).orElse(row);
            log.info("归档完成并核对通过: taskId={} key={} comments={} products={}",
                    msg.taskId(), row.getArchiveKey(), expectedComments(msg), expectedProducts(msg));
            return new ArchiveOutcome(verified, State.VERIFIED);
        } catch (CollectArchiveException e) {
            release(row, e);
            throw e;
        } catch (RuntimeException e) {
            CollectArchiveException wrapped = CollectArchiveException.retryable(
                    "HIVE_ARCHIVE_FAILED", e.getClass().getSimpleName() + ": " + e.getMessage());
            release(row, wrapped);
            throw wrapped;
        }
    }

    /** 分片是否已全部核对通过。 */
    public boolean allChunksVerified(Long taskId, String resultKey, int chunkTotal) {
        long verified = archives.countByTaskIdAndResultKeyAndStatus(taskId, resultKey, "VERIFIED");
        return verified >= Math.max(chunkTotal, 1);
    }

    /** 汇总某次执行已核对的条数。 */
    public int[] verifiedRowCounts(Long taskId, String resultKey) {
        int comments = 0;
        int products = 0;
        for (CollectArchive a : archives.findByTaskIdAndResultKey(taskId, resultKey)) {
            if (!"VERIFIED".equals(a.getStatus())) {
                continue;
            }
            comments += a.getCommentRows() == null ? 0 : a.getCommentRows();
            products += a.getProductRows() == null ? 0 : a.getProductRows();
        }
        return new int[]{comments, products};
    }

    // ------------------------------------------------------------------ 台账

    private CollectArchive ensureLedger(CollectResultMessage msg, CollectTask task) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CollectArchive row = tx.execute(status -> {
            CollectArchive existing = archives
                    .findByTaskIdAndResultKeyAndChunkIndex(msg.taskId(), msg.resultKey(), msg.chunkIndex())
                    .orElse(null);
            String digest = digest(msg);
            if (existing == null) {
                try {
                    CollectArchive a = new CollectArchive();
                    a.setTaskId(msg.taskId());
                    a.setBatchId(msg.batchId());
                    a.setResultKey(msg.resultKey());
                    a.setChunkIndex(msg.chunkIndex());
                    a.setChunkTotal(msg.chunkTotal());
                    a.setEventId(msg.eventId());
                    a.setArchiveKey(archiveKey(msg));
                    a.setExecutionVersion(msg.executionVersion() == null ? 1 : msg.executionVersion());
                    a.setDt(businessDate(msg.collectedAt()));
                    a.setHiveBatchId(msg.batchId());
                    a.setExpectedComments(expectedComments(msg));
                    a.setExpectedProducts(expectedProducts(msg));
                    a.setPayloadDigest(digest);
                    a.setStatus("PENDING");
                    a.setAttempts(0);
                    a.setCreatedAt(LocalDateTime.now());
                    return archives.saveAndFlush(a);
                } catch (DataIntegrityViolationException race) {
                    // 并发投递：另一个消费者先建了台账，复用它
                    existing = archives
                            .findByTaskIdAndResultKeyAndChunkIndex(msg.taskId(), msg.resultKey(), msg.chunkIndex())
                            .orElseThrow(() -> race);
                }
            }
            checkConsistency(existing, msg, digest);
            return existing;
        });
        if (row == null) {
            throw CollectArchiveException.retryable("ARCHIVE_LEDGER_FAILED", "归档台账创建失败");
        }
        if ("FAILED".equals(row.getStatus())) {
            throw CollectArchiveException.permanent("ARCHIVE_EXHAUSTED",
                    "归档重试已耗尽：" + (row.getLastError() == null ? "未知原因" : row.getLastError()));
        }
        return row;
    }

    /** 同一个键必须对应同一份内容与同一套分片定义，否则拒绝覆盖并留痕。 */
    private void checkConsistency(CollectArchive existing, CollectResultMessage msg, String digest) {
        if (existing.getChunkTotal() != null && !existing.getChunkTotal().equals(msg.chunkTotal())) {
            audit.log(msg.taskId(), msg.batchId(), "ARCHIVE_KEY_CONFLICT",
                    "分片定义冲突: key=" + existing.getArchiveKey() + " 已有 total=" + existing.getChunkTotal()
                            + "，本次 total=" + msg.chunkTotal(), "archive");
            throw CollectArchiveException.permanent("ARCHIVE_KEY_CONFLICT",
                    "同一归档键的分片总数不一致：已有 " + existing.getChunkTotal() + "，本次 " + msg.chunkTotal());
        }
        if (existing.getPayloadDigest() != null && !existing.getPayloadDigest().equals(digest)) {
            audit.log(msg.taskId(), msg.batchId(), "ARCHIVE_KEY_CONFLICT",
                    "载荷摘要不一致: key=" + existing.getArchiveKey()
                            + " 已有=" + existing.getPayloadDigest() + " 本次=" + digest, "archive");
            throw CollectArchiveException.permanent("ARCHIVE_KEY_CONFLICT",
                    "同一归档键收到不同内容，拒绝覆盖: " + existing.getArchiveKey());
        }
    }

    /** 保存前核对消息与任务的批次归属，别人的结果不能写进这个任务的归档。 */
    private void checkOwnership(CollectResultMessage msg, CollectTask task) {
        if (task.getBatchId() == null || !task.getBatchId().equals(msg.batchId())) {
            audit.log(msg.taskId(), msg.batchId(), "ARCHIVE_REJECTED",
                    "批次归属不一致: 任务属于 " + task.getBatchId() + "，消息声称 " + msg.batchId(), "archive");
            throw CollectArchiveException.permanent("BATCH_MISMATCH",
                    "结果消息的批次与任务不一致：任务 " + task.getBatchId() + "，消息 " + msg.batchId());
        }
    }

    // ------------------------------------------------------------------ 写入与核对

    private void writeAndVerify(CollectResultMessage msg, CollectArchive row) {
        if (!properties.getHive().isEnabled()) {
            throw CollectArchiveException.retryable("HIVE_DISABLED",
                    "Hive 归档未启用（eagle.collect.v3.hive.enabled=false），无法完成原始归档");
        }
        hive.ensureSchema();
        int expectedProducts = expectedProducts(msg);
        int expectedComments = expectedComments(msg);
        String source = msg.source() == null ? "UNKNOWN" : msg.source();
        String productId = msg.product() == null ? null : msg.product().sourceProductId();

        if (expectedProducts > 0) {
            hive.writeProductUnit(row.getDt(), row.getHiveBatchId(), row.getArchiveKey(), msg.taskId(),
                    msg.eventId(), msg.resultKey(), msg.chunkIndex(), source,
                    msg.product().sourceProductId(), msg.product().title(), msg.collectedAt(),
                    msg.product().payload());
        }
        if (expectedComments > 0) {
            hive.writeCommentUnit(row.getDt(), row.getHiveBatchId(), row.getArchiveKey(), msg.taskId(),
                    msg.eventId(), msg.resultKey(), msg.chunkIndex(), source, productId,
                    msg.collectedAt(), msg.comments());
        }

        // 核对：条数必须"恰好等于"，少一条、多一条、分片不齐都不算 VERIFIED。
        // 多出来的部分通常来自历史追加写入或旧的半成品，重放整分区覆盖即可修好，因此记为可重试。
        long productRows = hive.countUnit(HiveArchiveService.TABLE_PRODUCT,
                row.getDt(), row.getHiveBatchId(), row.getArchiveKey());
        long commentRows = hive.countUnit(HiveArchiveService.TABLE_COMMENT,
                row.getDt(), row.getHiveBatchId(), row.getArchiveKey());
        if (productRows != expectedProducts) {
            throw CollectArchiveException.retryable("HIVE_COUNT_MISMATCH",
                    "Hive 商品归档条数不一致：期望 " + expectedProducts + "，实际 " + productRows);
        }
        if (commentRows != expectedComments) {
            throw CollectArchiveException.retryable("HIVE_COUNT_MISMATCH",
                    "Hive 评论归档条数不一致：期望 " + expectedComments + "，实际 " + commentRows);
        }
        if (expectedComments > 0) {
            List<String> ids = new ArrayList<>(hive.commentIdsUnit(
                    row.getDt(), row.getHiveBatchId(), row.getArchiveKey()));
            Set<String> expected = new HashSet<>();
            for (CollectResultMessage.ResultComment c : msg.comments()) {
                expected.add(c.sourceCommentId());
            }
            Set<String> actual = new HashSet<>(ids);
            if (ids.size() != expectedComments || !actual.equals(expected)) {
                throw CollectArchiveException.retryable("HIVE_DETAIL_MISMATCH",
                        "Hive 评论明细与消息不一致：期望 " + expected.size() + " 个稳定 ID，实际 " + actual.size());
            }
        }
    }

    /** 归还未通过：可重试就退回 PENDING，尝试次数耗尽才收敛 FAILED。 */
    private void release(CollectArchive row, CollectArchiveException e) {
        // 读库里的最新 attempts：领取时 +1 了，用内存里的旧值会少算一次
        CollectArchive fresh = archives.findById(row.getId()).orElse(row);
        int attempts = fresh.getAttempts() == null ? 0 : fresh.getAttempts();
        int max = Math.max(properties.getArchive().getMaxAttempts(), 1);
        boolean exhausted = e.permanent() || attempts >= max;
        String status = exhausted ? "FAILED" : "PENDING";
        archives.release(row.getId(), status, truncate(e.code() + ": " + e.getMessage()));
        if (exhausted) {
            audit.log(row.getTaskId(), row.getBatchId(), "ARCHIVE_FAILED",
                    "归档收敛为失败: key=" + row.getArchiveKey() + " code=" + e.code()
                            + " attempts=" + attempts + " reason=" + e.getMessage(), "archive");
            log.error("归档收敛为失败: key={} code={} reason={}", row.getArchiveKey(), e.code(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 工具

    static int expectedComments(CollectResultMessage msg) {
        return msg.comments() == null ? 0 : msg.comments().size();
    }

    static int expectedProducts(CollectResultMessage msg) {
        return msg.product() == null ? 0 : 1;
    }

    /**
     * 稳定归档键：任务 + 业务执行版本 + 结果键 + 分片号。
     *
     * <p>第 1 版沿用旧格式（{@code taskId:resultKey:chunk}），这样升级前已归档的数据不用搬家；
     * 第 2 版起插入 {@code v2} 段，让「补偿后的新产物」与「上一轮有效归档」在 Hive 里落在不同分区，
     * 旧版本的迟到写入再也不可能覆盖新版本的证据。
     */
    static String archiveKey(CollectResultMessage msg) {
        int version = msg.executionVersion() == null ? 1 : msg.executionVersion();
        String base = msg.taskId() + ":" + msg.resultKey() + ":" + msg.chunkIndex();
        return version <= 1 ? base
                : msg.taskId() + ":v" + version + ":" + msg.resultKey() + ":" + msg.chunkIndex();
    }

    /**
     * 载荷摘要：把「该写进 Hive 的那部分内容」规范化后取 SHA-256。
     *
     * <p>评论按稳定 ID 排序后再算，避免消息里顺序不同被误判成内容冲突。
     */
    static String digest(CollectResultMessage msg) {
        StringBuilder sb = new StringBuilder();
        if (msg.product() != null) {
            sb.append("P|").append(nz(msg.product().sourceProductId())).append('|')
                    .append(nz(msg.product().title())).append('|').append(nz(msg.product().payload())).append('\n');
        }
        if (msg.comments() != null) {
            msg.comments().stream()
                    .sorted((a, b) -> nz(a.sourceCommentId()).compareTo(nz(b.sourceCommentId())))
                    .forEach(c -> sb.append("C|").append(nz(c.sourceCommentId())).append('|')
                            .append(nz(c.content())).append('|').append(nz(c.publishTime())).append('|')
                            .append(c.score() == null ? "" : c.score()).append('\n'));
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("摘要计算失败", e);
        }
    }

    /** 采集业务日（北京时间）；解析失败按当天算，不让格式问题卡住归档。 */
    static String businessDate(String collectedAt) {
        try {
            return OffsetDateTime.parse(collectedAt).atZoneSameInstant(
                    com.xiaomi.eagle.collect.contract.CollectContracts.BUSINESS_ZONE).toLocalDate().toString();
        } catch (Exception ignore) {
            // 继续尝试本地时间格式
        }
        try {
            return LocalDateTime.parse(collectedAt).toLocalDate().toString();
        } catch (Exception ignore) {
            return LocalDate.now(com.xiaomi.eagle.collect.contract.CollectContracts.BUSINESS_ZONE).toString();
        }
    }

    private static String ownerTag() {
        return "inst-" + System.getProperty("eagle.instance", "local") + "-t" + Thread.currentThread().getId();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 1000 ? s.substring(0, 1000) : s;
    }
}
