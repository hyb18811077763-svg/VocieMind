package com.xiaomi.eagle.search.sync;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ReviewIndexCoverageRepository;
import com.xiaomi.eagle.repository.ReviewOutboxRepository;
import com.xiaomi.eagle.repository.ReviewSyncStateRepository;
import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import com.xiaomi.eagle.search.es.ReviewDocument;
import com.xiaomi.eagle.search.es.ReviewDocumentMapper;
import com.xiaomi.eagle.search.es.ReviewIndexGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 评论 → ES 的同步：Outbox 增量 + 历史回填。
 *
 * <p>ES 的 HTTP 调用不放在数据库事务里：先读待同步事件，事务外批量写 ES，再在一个短事务里记账。
 * 写失败的批次整体重试（ES 侧按评论 ID + 版本幂等），不会重复计数。
 */
@Slf4j
@Service
public class ReviewSyncService {

    private final ReviewOutboxRepository outboxRepository;
    private final ReviewSyncStateRepository stateRepository;
    private final CommentRepository commentRepository;
    private final ReviewDocumentMapper mapper;
    private final EsProperties properties;
    private final com.xiaomi.eagle.repository.ReviewImportBatchRepository importBatchRepository;
    private final org.springframework.beans.factory.ObjectProvider<com.xiaomi.eagle.service.BeautyDemoDatasetService> datasetService;
    private final ReviewIndexCoverageRepository coverageRepository;
    private final ObjectProvider<EsReviewSearchPort> esPortProvider;
    private final ObjectProvider<ReviewIndexGateway> gatewayProvider;
    private final TransactionTemplate transactionTemplate;

    public ReviewSyncService(ReviewOutboxRepository outboxRepository,
                             ReviewSyncStateRepository stateRepository,
                             CommentRepository commentRepository,
                             ReviewDocumentMapper mapper,
                             EsProperties properties,
                             com.xiaomi.eagle.repository.ReviewImportBatchRepository importBatchRepository,
                             org.springframework.beans.factory.ObjectProvider<com.xiaomi.eagle.service.BeautyDemoDatasetService> datasetService,
                             ReviewIndexCoverageRepository coverageRepository,
                             ObjectProvider<EsReviewSearchPort> esPortProvider,
                             ObjectProvider<ReviewIndexGateway> gatewayProvider,
                             TransactionTemplate transactionTemplate) {
        this.outboxRepository = outboxRepository;
        this.stateRepository = stateRepository;
        this.commentRepository = commentRepository;
        this.mapper = mapper;
        this.properties = properties;
        this.importBatchRepository = importBatchRepository;
        this.datasetService = datasetService;
        this.coverageRepository = coverageRepository;
        this.esPortProvider = esPortProvider;
        this.gatewayProvider = gatewayProvider;
        this.transactionTemplate = transactionTemplate;
    }

    public boolean enabled() {
        return properties.isEnabled() && gatewayProvider.getIfAvailable() != null;
    }

    public ReviewIndexGateway gateway() {
        return gatewayProvider.getIfAvailable();
    }

    /** 与评论写入同一事务：评论落库成功，事件才存在；回滚则一起消失。 */
    public void record(List<Comment> comments, String datasetKey) {
        if (comments == null || comments.isEmpty()) {
            return;
        }
        List<ReviewOutbox> rows = new ArrayList<>();
        for (Comment comment : comments) {
            ReviewOutbox row = new ReviewOutbox();
            row.setCommentId(comment.getId());
            row.setDatasetKey(datasetKey);
            row.setAction(ReviewOutbox.UPSERT);
            row.setBizDate(bizDateOf(comment.getPublishTime()));
            row.setDocVersion(mapper.nextVersion());
            rows.add(row);
        }
        outboxRepository.saveAll(rows);
        log.debug("评论索引事件已入 Outbox rows={} dataset={}", rows.size(), datasetKey);
    }

    public void recordDelete(long commentId, String datasetKey, java.time.LocalDate bizDate) {
        ReviewOutbox row = new ReviewOutbox();
        row.setCommentId(commentId);
        row.setDatasetKey(datasetKey);
        row.setBizDate(bizDate);
        row.setAction(ReviewOutbox.DELETE);
        row.setDocVersion(mapper.nextVersion());
        outboxRepository.save(row);
    }

    /** 上海业务日：索引的 bizDate 与日报窗口都用它，避免时区差异让同一条评论落错天。 */
    static java.time.LocalDate bizDateOf(java.time.LocalDateTime publishTime) {
        return publishTime == null ? null : publishTime.toLocalDate();
    }


    // ------------------------------------------------------------------ 完成凭据

    /** 一天（或一段窗口）的完成凭据：关系库预期、未消费事件、ES 可见三者对账。 */
    public record DayCoverage(LocalDate bizDate, long expected, long indexed, long pending, long failed,
                              String status, String watermark, String indexVersion, String message,
                              String sourceVersion) {

        public boolean ready() {
            return ReviewIndexCoverage.READY.equals(status);
        }

        public boolean zeroConfirmed() {
            return ready() && expected == 0L && indexed == 0L;
        }
    }

    /**
     * 计算并按「数据集 + 业务日」落库完成凭据。
     *
     * <p>只有 {@link ReviewIndexCoverage#READY} 才允许日报把该日解释成「有数据」或「确认零条」；
     * 部分同步、待重试、条数不符、ES 查询异常分别落 PENDING/FAILED/MISSING/UNKNOWN。
     */
    public DayCoverage refreshCoverage(String datasetKey, LocalDate bizDate) {
        return computeCoverage(datasetKey, bizDate, true);
    }

    /** 只读核对：不写凭据表，供日报就绪这类只读链路使用。 */
    public DayCoverage coverage(String datasetKey, LocalDate bizDate) {
        return computeCoverage(datasetKey, bizDate, false);
    }

    private DayCoverage computeCoverage(String datasetKey, LocalDate bizDate, boolean persist) {
        if (bizDate == null || datasetKey == null || datasetKey.isBlank()) {
            return new DayCoverage(bizDate, 0L, 0L, 0L, 0L, ReviewIndexCoverage.UNKNOWN, null, null,
                    "缺少数据集或业务日期，无法核对索引覆盖", null);
        }
        LocalDateTime start = bizDate.atStartOfDay();
        LocalDateTime end = bizDate.plusDays(1).atStartOfDay();
        // 源条数必须按本数据集数：直接数当天全部评论，会把别的数据集导入的评论算进来，
        // 于是「索引 180 / 源 260」永远对不上，日报被永久卡在等待。
        String legacyKey = com.xiaomi.eagle.search.es.DatasetKeys.legacyOf(datasetKey);
        long expected = commentRepository.countByPublishTimeBetween(start, end)
                - commentRepository.countForeignDatasetBetween(datasetKey, legacyKey, start, end);
        long pending = outboxRepository.countByDatasetKeyAndBizDateAndStatus(datasetKey, bizDate,
                ReviewOutbox.PENDING);
        long failed = outboxRepository.countByDatasetKeyAndBizDateAndStatus(datasetKey, bizDate,
                ReviewOutbox.FAILED);

        long indexed = 0L;
        String watermark = null;
        String indexVersion = null;
        String status;
        String message = null;
        EsReviewSearchPort port = esPortProvider.getIfAvailable();
        if (port == null || !properties.isEnabled()) {
            status = ReviewIndexCoverage.UNKNOWN;
            message = "ES 未启用，无法核对索引覆盖";
        } else {
            try {
                EsReviewSearchPort.Watermark window = port.window(datasetKey, bizDate, bizDate.plusDays(1), null);
                indexed = window.count();
                watermark = window.watermark();
                indexVersion = window.indexVersion();
                if (failed > 0L) {
                    status = ReviewIndexCoverage.FAILED;
                    message = "有 " + failed + " 条变更重试耗尽，需要重放";
                } else if (pending > 0L) {
                    status = ReviewIndexCoverage.PENDING;
                    message = "还有 " + pending + " 条变更未写入索引";
                } else if (indexed != expected) {
                    status = ReviewIndexCoverage.MISSING;
                    message = "索引可见 " + indexed + " 条，源数据 " + expected + " 条";
                } else {
                    status = ReviewIndexCoverage.READY;
                    message = expected == 0L ? "已确认该日零评论" : null;
                }
            } catch (RuntimeException e) {
                status = ReviewIndexCoverage.UNKNOWN;
                message = "索引查询失败：" + e.getMessage();
            }
        }
        String sourceVersion = "db:" + expected + "|es:" + indexed;
        DayCoverage result = new DayCoverage(bizDate, expected, indexed, pending, failed, status, watermark,
                indexVersion, message, sourceVersion);
        if (persist) {
            persistCoverage(datasetKey, result);
        }
        return result;
    }

    /** 窗口内逐日核对，返回按日期升序的凭据。 */
    public List<DayCoverage> refreshCoverage(String datasetKey, LocalDate start, LocalDate endExclusive) {
        List<DayCoverage> list = new ArrayList<>();
        if (start == null) {
            return list;
        }
        LocalDate end = endExclusive == null ? start.plusDays(1) : endExclusive;
        for (LocalDate day = start; day.isBefore(end); day = day.plusDays(1)) {
            list.add(refreshCoverage(datasetKey, day));
        }
        return list;
    }

    /** 快照/就绪读凭据时不写库，避免只读链路触发更新。 */
    public Optional<DayCoverage> storedCoverage(String datasetKey, LocalDate bizDate) {
        return coverageRepository.findByDatasetKeyAndBizDate(datasetKey, bizDate)
                .map(row -> new DayCoverage(row.getBizDate(), row.getExpectedCount(), row.getIndexedCount(),
                        row.getPendingCount(), row.getFailedCount(), row.getStatus(), null,
                        row.getIndexVersion(), row.getMessage(), row.getSourceVersion()));
    }

    private void persistCoverage(String datasetKey, DayCoverage day) {
        if (day.bizDate() == null || datasetKey == null || datasetKey.isBlank()) {
            return;
        }
        try {
            ReviewIndexCoverage row = coverageRepository.findByDatasetKeyAndBizDate(datasetKey, day.bizDate())
                    .orElseGet(ReviewIndexCoverage::new);
            row.setDatasetKey(datasetKey);
            row.setBizDate(day.bizDate());
            row.setRangeStart(day.bizDate().atStartOfDay());
            row.setRangeEnd(day.bizDate().plusDays(1).atStartOfDay());
            row.setExpectedCount(day.expected());
            row.setIndexedCount(day.indexed());
            row.setPendingCount(day.pending());
            row.setFailedCount(day.failed());
            row.setStatus(day.status());
            row.setMessage(day.message());
            row.setSourceVersion(day.sourceVersion());
            row.setIndexVersion(day.indexVersion());
            row.setCheckedAt(LocalDateTime.now());
            coverageRepository.save(row);
        } catch (RuntimeException e) {
            // 凭据落库失败不影响本次判断：调用方拿到的仍是刚刚算出的实时结果。
            log.debug("索引完成凭据落库失败 dataset={} date={}：{}", datasetKey, day.bizDate(), e.getMessage());
        }
    }

    /** 消费一批待同步事件。返回 {indexed, failed}。 */
    public Map<String, Object> flushOnce(int max) {
        if (!enabled()) {
            return Map.of("indexed", 0, "failed", 0);
        }
        List<ReviewOutbox> rows = outboxRepository.findDispatchable(LocalDateTime.now(),
                PageRequest.of(0, Math.max(max, 1)));
        if (rows.isEmpty()) {
            return Map.of("indexed", 0, "failed", 0);
        }
        Map<Long, Comment> comments = commentRepository.findAllById(
                        rows.stream().map(ReviewOutbox::getCommentId).distinct().toList())
                .stream().collect(Collectors.toMap(Comment::getId, Function.identity()));

        List<ReviewDocument> upserts = new ArrayList<>();
        List<ReviewDocument> deletes = new ArrayList<>();
        for (ReviewOutbox row : rows) {
            Comment comment = comments.get(row.getCommentId());
            if (row.getBizDate() == null && comment != null) {
                // 兼容改造前入队的事件：补上业务日，完成凭据才能按日核对
                row.setBizDate(bizDateOf(comment.getPublishTime()));
            }
            if (ReviewOutbox.DELETE.equals(row.getAction()) || comment == null) {
                deletes.add(ReviewDocument.tombstone(row.getCommentId(), row.getDatasetKey(), row.getDocVersion()));
            } else {
                upserts.add(mapper.toDocument(comment, row.getDatasetKey(), row.getDocVersion()));
            }
        }

        ReviewIndexGateway gateway = gateway();
        int indexed = 0;
        int failed = 0;
        String error = null;
        try {
            if (!upserts.isEmpty()) {
                ReviewIndexGateway.BulkResult result = gateway.bulkUpsert(upserts);
                indexed += result.indexed() + result.stale();
                failed += result.failed();
                error = result.errors().isEmpty() ? null : String.join("; ", result.errors());
            }
            if (!deletes.isEmpty()) {
                // 删除写 tombstone（deleted=true）而不是物理删档：迟到的旧更新拿着更高版本
                // 也无法让已删除评论复活，聚合与搜索仍按 deleted=false 排除。
                ReviewIndexGateway.BulkResult result = gateway.bulkUpsert(deletes);
                indexed += result.indexed() + result.stale();
                failed += result.failed();
                error = error != null ? error : (result.errors().isEmpty() ? null : String.join("; ", result.errors()));
            }
            if (properties.isRefreshAfterWrite()) {
                gateway.refresh();
            }
        } catch (IOException e) {
            failed = rows.size();
            error = e.getMessage();
        }

        String failure = error;
        int failedCount = failed;
        transactionTemplate.executeWithoutResult(status -> {
            boolean batchFailed = failedCount > 0;
            for (ReviewOutbox row : rows) {
                if (batchFailed) {
                    row.setAttempts(row.getAttempts() + 1);
                    row.setStatus(row.getAttempts() >= properties.getSyncMaxAttempts()
                            ? ReviewOutbox.FAILED : ReviewOutbox.PENDING);
                    row.setLastError(clip(failure));
                    row.setNextAttemptAt(LocalDateTime.now()
                            .plusSeconds((long) properties.getSyncRetryDelaySeconds() * Math.max(row.getAttempts(), 1)));
                } else {
                    row.setStatus(ReviewOutbox.DONE);
                    row.setLastError(null);
                    row.setNextAttemptAt(null);
                }
                row.setUpdatedAt(LocalDateTime.now());
            }
            outboxRepository.saveAll(rows);
        });
        if (failedCount > 0) {
            log.warn("评论索引批次部分失败 rows={} failed={} err={}", rows.size(), failedCount, failure);
        }
        return Map.of("indexed", indexed, "failed", failedCount);
    }

    // ------------------------------------------------------------------ 回填

    /** 开一次历史回填；已有进行中的回填则直接返回它。 */
    public ReviewSyncState startBackfill(String datasetKey) {
        Optional<ReviewSyncState> running = stateRepository.findFirstByStatusOrderByIdDesc(ReviewSyncState.RUNNING);
        if (running.isPresent()) {
            return running.get();
        }
        ReviewSyncState state = new ReviewSyncState();
        state.setIndexName(properties.getIndex());
        state.setDatasetKey(datasetKey);
        state.setCursorId(0L);
        state.setMaxId(commentRepository.maxCommentId() == null ? 0L : commentRepository.maxCommentId());
        state.setStatus(ReviewSyncState.RUNNING);
        state.setMessage("回填已开始");
        return stateRepository.save(state);
    }

    /** 推进一步回填（按主键游标分页）。返回更新后的进度。 */
    public ReviewSyncState backfillStep(int pageSize) {
        Optional<ReviewSyncState> running = stateRepository.findFirstByStatusOrderByIdDesc(ReviewSyncState.RUNNING);
        if (running.isEmpty() || !enabled()) {
            return running.orElse(null);
        }
        ReviewSyncState state = running.get();
        List<Comment> page = commentRepository.findByIdGreaterThanOrderByIdAsc(state.getCursorId(),
                PageRequest.of(0, Math.max(pageSize, 1)));
        if (page.isEmpty()) {
            state.setStatus(ReviewSyncState.DONE);
            state.setMessage("回填完成");
            state.setUpdatedAt(LocalDateTime.now());
            return stateRepository.save(state);
        }
        long version = mapper.nextVersion();
        List<ReviewDocument> docs = page.stream()
                .map(c -> mapper.toDocument(c, resolveDatasetKey(c, state.getDatasetKey()), version + c.getId() % 1000))
                .toList();
        int failed = 0;
        String error = null;
        try {
            ReviewIndexGateway.BulkResult result = gateway().bulkUpsert(docs);
            failed = result.failed();
            error = result.errors().isEmpty() ? null : String.join("; ", result.errors());
        } catch (IOException e) {
            failed = docs.size();
            error = e.getMessage();
        }
        long indexed = docs.size() - failed;
        state.setCursorId(page.get(page.size() - 1).getId());
        state.setIndexed(state.getIndexed() + indexed);
        state.setFailed(state.getFailed() + failed);
        state.setUpdatedAt(LocalDateTime.now());
        if (failed > 0) {
            state.setMessage(clip("最近一批失败 " + failed + " 条：" + error));
        }
        if (state.getCursorId() >= state.getMaxId()) {
            state.setStatus(ReviewSyncState.DONE);
            state.setMessage("回填完成");
            try {
                gateway().refresh();
            } catch (IOException e) {
                log.warn("回填后 refresh 失败：{}", e.getMessage());
            }
        }
        return stateRepository.save(state);
    }

    /** 把可重试的失败事件重新排进队列（运维手动补数据用）。 */
    public int replayFailed() {
        List<ReviewOutbox> failed = outboxRepository.findTop200ByStatusOrderByIdAsc(ReviewOutbox.FAILED);
        for (ReviewOutbox row : failed) {
            row.setStatus(ReviewOutbox.PENDING);
            row.setAttempts(0);
            row.setNextAttemptAt(null);
            row.setUpdatedAt(LocalDateTime.now());
        }
        outboxRepository.saveAll(failed);
        return failed.size();
    }

    /**
     * 按业务日期窗口重建索引：运维补数、切新物理索引、验证别名都用它。
     * 一条评论一条文档，版本取当前时间戳，重复执行只会覆盖不会翻倍。
     */
    public Map<String, Object> rebuild(java.time.LocalDate start, java.time.LocalDate endExclusive,
                                       String datasetKey, int batchSize) {
        ReviewIndexGateway gateway = gateway();
        if (gateway == null) {
            throw new IllegalStateException("ES 未启用");
        }
        int size = Math.max(1, Math.min(batchSize, 2000));
        java.time.LocalDateTime from = start.atStartOfDay();
        java.time.LocalDateTime to = endExclusive.atStartOfDay();
        long indexed = 0;
        long failed = 0;
        long cursor = 0L;
        for (int page = 0; page < 10_000; page++) {
            List<Comment> comments = commentRepository
                    .findByIdGreaterThanAndPublishTimeGreaterThanEqualAndPublishTimeLessThanOrderByIdAsc(
                            cursor, from, to, org.springframework.data.domain.PageRequest.of(0, size));
            if (comments.isEmpty()) {
                break;
            }
            List<ReviewDocument> docs = new java.util.ArrayList<>(comments.size());
            for (Comment comment : comments) {
                docs.add(mapper.toDocument(comment, resolveDatasetKey(comment, datasetKey), mapper.nextVersion()));
            }
            try {
                ReviewIndexGateway.BulkResult result = gateway.bulkUpsert(docs);
                indexed += result.indexed() + result.stale();
                failed += result.errors().size();
            } catch (IOException e) {
                failed += docs.size();
                log.warn("重建批次失败 size={} err={}", docs.size(), e.getMessage());
            }
            if (comments.size() < size) {
                break;
            }
            // 游标推进：用主键，同一发布时间的多条评论不会被跳过
            cursor = comments.get(comments.size() - 1).getId();
        }
        gateway.refreshQuietly();
        return Map.of("indexed", indexed, "failed", failed, "from", start.toString(), "to", endExclusive.toString());
    }

    /**
     * 一条评论属于哪个数据集：优先显式传入，其次按导入批次查，最后按当前数据集兜底。
     * 索引里的 {@code datasetKey} 必须和日报/就绪用的完全一致，否则按数据集过滤会查空。
     */
    /** 当前默认数据集键（无批次归属的样例数据走这个）。 */
    public String defaultDatasetKey() {
        return resolveDatasetKey(new Comment(), null);
    }

    public String resolveDatasetKey(Comment comment, String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        if (comment.getBatchNo() != null && !comment.getBatchNo().isBlank()) {
            String fromBatch = importBatchRepository.findByBatchNo(comment.getBatchNo())
                    .map(b -> b.getDatasetKey()).orElse(null);
            if (fromBatch != null && !fromBatch.isBlank()) {
                return fromBatch;
            }
        }
        com.xiaomi.eagle.service.BeautyDemoDatasetService service = datasetService.getIfAvailable();
        if (service != null) {
            try {
                com.xiaomi.eagle.dto.ViewModels.DatasetView view = service.current();
                if (view != null && view.getIndustry() != null) {
                    return com.xiaomi.eagle.report.ReportModels.ReportScope.datasetKeyOf(
                            view.getIndustry(), Boolean.TRUE.equals(view.getSimulated()));
                }
            } catch (RuntimeException e) {
                log.debug("数据集兜底失败：{}", e.getMessage());
            }
        }
        return null;
    }

    public Map<String, Object> status() {
        ReviewIndexGateway gateway = gateway();
        ReviewIndexGateway.IndexHealth health = gateway == null
                ? ReviewIndexGateway.IndexHealth.down(properties.getIndex(), properties.getAlias(), "ES 未启用")
                : gateway.health();
        ReviewSyncState state = stateRepository.findFirstByOrderByIdDesc().orElse(null);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("enabled", enabled());
        out.put("index", properties.getIndex());
        out.put("alias", properties.getAlias());
        out.put("healthy", health.ok());
        out.put("docCount", health.docCount());
        out.put("watermark", health.watermark());
        out.put("healthError", health.error());
        out.put("pending", outboxRepository.countByStatus(ReviewOutbox.PENDING));
        out.put("failed", outboxRepository.countByStatus(ReviewOutbox.FAILED));
        out.put("backfill", state);
        return out;
    }

    private String clip(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= 380 ? message : message.substring(0, 380) + "…";
    }
}
