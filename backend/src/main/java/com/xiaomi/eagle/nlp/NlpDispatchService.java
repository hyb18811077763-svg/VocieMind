package com.xiaomi.eagle.nlp;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 独立 NLP 调度：Hive 治理合格 → MySQL 任务（幂等）→ 百度初判 → 复核 → 发布。
 *
 * <p>幂等键是 {@code source|commentId|govVersion}：治理版本变了就是新任务，
 * 同一版本重复跑不会重复建任务。
 *
 * <p>百度未配置时任务停在 WAITING_BAIDU，并记录原因；
 * 不把「没配置/调不通」当成「语义不确定」，也不整批转 DeepSeek。
 */
@Slf4j
@Service
public class NlpDispatchService {

    private final NlpProperties properties;
    private final NlpTaskRepository taskRepository;
    private final NlpGateService gate;
    private final DeepSeekReviewService reviewService;
    private final NlpPublishService publishService;
    private final ObjectProvider<BaiduNlpPort> baiduProvider;

    private final AtomicBoolean running = new AtomicBoolean(false);

    public NlpDispatchService(NlpProperties properties, NlpTaskRepository taskRepository, NlpGateService gate,
                              DeepSeekReviewService reviewService, NlpPublishService publishService,
                              ObjectProvider<BaiduNlpPort> baiduProvider) {
        this.properties = properties;
        this.taskRepository = taskRepository;
        this.gate = gate;
        this.reviewService = reviewService;
        this.publishService = publishService;
        this.baiduProvider = baiduProvider;
    }

    @Scheduled(fixedDelayString = "${eagle.nlp.dispatch-interval-ms:60000}")
    public void scheduled() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("NLP 调度失败：{}", e.getMessage());
        }
    }

    /** 一轮完整推进：先同步治理合格数据，再处理任务。 */
    public Map<String, Object> runOnce() {
        if (!running.compareAndSet(false, true)) {
            return Map.of("skipped", true, "reason", "上一轮还在跑");
        }
        try {
            int ingested = ingest();
            Map<String, Integer> processed = process();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("ingested", ingested);
            summary.putAll(processed);
            return summary;
        } finally {
            running.set(false);
        }
    }

    /** 从 Hive 读最新治理版本的合格记录，幂等写任务表。 */
    public int ingest() {
        Integer version = latestGovVersion();
        if (version == null) {
            return 0;
        }
        String sql = "select archive_key, task_id, batch_id, source, source_product_id, source_comment_id, "
                + "content, publish_time, score, sku from " + properties.getGovDatabase() + "." + properties.getGovTable()
                + " where gov_version = ? and gate = 'PASS' and dedupe_status = 'UNIQUE'";
        int added = 0;
        DriverManager.setLoginTimeout(properties.getHiveTimeoutSeconds());
        try (Connection conn = hiveConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String key = taskKey(rs.getString("source"), rs.getString("source_comment_id"), version);
                    if (taskRepository.existsByTaskKey(key)) {
                        continue;
                    }
                    NlpTask task = new NlpTask();
                    task.setTaskKey(key);
                    task.setGovVersion(version);
                    task.setArchiveKey(rs.getString("archive_key"));
                    task.setCollectTaskId(rs.getLong("task_id"));
                    task.setBatchId(rs.getLong("batch_id"));
                    task.setSource(rs.getString("source"));
                    task.setSourceProductId(rs.getString("source_product_id"));
                    task.setSourceCommentId(rs.getString("source_comment_id"));
                    task.setContent(rs.getString("content"));
                    task.setPublishTime(rs.getString("publish_time"));
                    task.setScore(rs.getInt("score"));
                    // 治理已 PASS，SKU 必须来自 Spark 关联结果；这里再置空等于把商品维度丢掉，
                    // 下游发布就没有 SKU、看板按商品聚合全部落空（实测 631 条任务全 NULL）。
                    String sku = rs.getString("sku");
                    task.setSku(sku);
                    if (sku == null || sku.isBlank()) {
                        // 治理合格却拿不到 SKU = 数据异常，按门禁交人工，不冒充可发布结果
                        task.setStatus(NlpTask.NEED_HUMAN);
                        task.setGateReason("治理合格但 SKU 缺失，需人工补商品映射");
                    } else {
                        task.setStatus(NlpTask.PENDING);
                    }
                    taskRepository.save(task);
                    added++;
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取 Hive 治理结果失败: " + e.getMessage(), e);
        }
        int superseded = taskRepository.supersedeOlderThan(version);
        log.info("NLP 同步完成 govVersion={} 新增任务={} 作废旧版本任务={}", version, added, superseded);
        return added;
    }

    /** 处理待办任务：百度 → 门禁 → 复核 → 发布。 */
    public Map<String, Integer> process() {
        Map<String, Integer> stats = new LinkedHashMap<>();
        BaiduNlpPort baidu = baiduProvider.getIfAvailable();
        // 只记配置存在与否，绝不打印凭证
        log.info("NLP 本轮开始 baiduConfigured={}", baidu != null && baidu.configured());
        List<NlpTask> tasks = taskRepository.findByStatusInOrderByIdAsc(List.of(NlpTask.PENDING,
                        NlpTask.WAITING_BAIDU, NlpTask.REVIEWING, NlpTask.PUBLISH_PENDING),
                PageRequest.of(0, Math.max(properties.getMaxTasksPerRound(), 1)));
        for (NlpTask task : tasks) {
            String outcome = advance(task, baidu);
            stats.merge(outcome, 1, Integer::sum);
        }
        return stats;
    }

    private String advance(NlpTask task, BaiduNlpPort baidu) {
        try {
            if (NlpTask.PUBLISH_PENDING.equals(task.getStatus())) {
                return publish(task);
            }
            if (NlpTask.REVIEWING.equals(task.getStatus())) {
                return review(task);
            }
            if (baidu == null || !baidu.configured()) {
                if (task.getBaiduSkipReason() == null) {
                    task.setBaiduSkipReason("百度未配置（eagle.nlp.baidu.enabled=false 或缺凭证），等待配置后继续");
                    task.setStatus(NlpTask.WAITING_BAIDU);
                    task.setUpdatedAt(LocalDateTime.now());
                    taskRepository.save(task);
                }
                return "WAITING_BAIDU";
            }
            BaiduNlpPort.BaiduJudgement judgement = baidu.analyze(task.getContent());
            task.setBaiduSentiment(judgement.label());
            task.setBaiduConfidence(judgement.confidence());
            task.setBaiduOpinions(judgement.opinions().toString());
            task.setBaiduAt(LocalDateTime.now());
            task.setBaiduSkipReason(null);
            NlpGateService.Decision decision = gate.decide(judgement);
            applyDecision(task, decision);
            if (decision.pass()) {
                task.setStatus(NlpTask.PASSED);
                taskRepository.save(task);
                return publish(task);
            }
            task.setStatus(NlpTask.REVIEWING);
            taskRepository.save(task);
            return review(task);
        } catch (BaiduNlpPort.NotConfigured e) {
            task.setBaiduSkipReason(e.getMessage());
            task.setStatus(NlpTask.WAITING_BAIDU);
            taskRepository.save(task);
            return "WAITING_BAIDU";
        } catch (BaiduNlpPort.Technical e) {
            // 技术故障 ≠ 语义不确定：不送 DeepSeek 复核，按故障类别留痕后重试/失败
            NlpGateService.Decision decision = gate.technicalFailure(e);
            applyDecision(task, decision);
            task.setAttempts(task.getAttempts() == null ? 1 : task.getAttempts() + 1);
            String detail = e.getMessage();
            task.setLastError(detail == null ? null : detail.substring(0, Math.min(500, detail.length())));
            task.setUpdatedAt(LocalDateTime.now());
            task.setStatus(task.getAttempts() >= 5 ? NlpTask.FAILED : NlpTask.PENDING);
            taskRepository.save(task);
            return decision.reason();
        } catch (NlpPublishService.PublishUnavailable e) {
            return markPublishPending(task, e.getMessage());
        } catch (RuntimeException e) {
            log.warn("NLP 任务处理失败 task={} err={}", task.getTaskKey(), e.getMessage());
            task.setLastError(e.getMessage());
            task.setStatus(NlpTask.FAILED);
            taskRepository.save(task);
            return "FAILED";
        }
    }

    private void applyDecision(NlpTask task, NlpGateService.Decision decision) {
        // 情感、标签、原因、阈值分开落库：事后能看出「是情感不确定还是标签没证据」
        task.setGateReason(decision.reason());
        task.setGateSentiment(decision.sentimentVerdict());
        task.setGateTag(decision.tagVerdict());
        task.setGateThreshold(decision.confidenceThreshold());
        if (!decision.tags().isEmpty()) {
            task.setTags(String.join(",", decision.tags()));
        }
        task.setUpdatedAt(LocalDateTime.now());
    }

    /**
     * 历史 WAITING_BAIDU 的安全恢复：只把「当前治理版本（或 TEST）」的任务放回 PENDING 重排队，
     * 不清空百度结论、不改历史文档；旧版本任务留给 ingest 的 supersede 作废，不复活。
     *
     * <p>恢复后不必重启：定时调度（60s/轮）与 {@code POST /api/nlp/run} 都会继续推进。
     */
    @Transactional
    public int resumeWaitingBaidu() {
        List<NlpTask> waiting = taskRepository.findByStatusOrderByIdAsc(NlpTask.WAITING_BAIDU);
        Integer current = taskRepository.maxGovVersion();
        List<NlpTask> resumed = new ArrayList<>();
        for (NlpTask task : waiting) {
            boolean currentVersion = "TEST".equalsIgnoreCase(task.getSourceKind())
                    || current == null || current.equals(task.getGovVersion());
            if (!currentVersion) {
                continue;
            }
            task.setStatus(NlpTask.PENDING);
            task.setBaiduSkipReason(null);
            task.setLastError(null);
            task.setUpdatedAt(LocalDateTime.now());
            resumed.add(task);
        }
        taskRepository.saveAll(resumed);
        log.info("NLP 恢复 WAITING_BAIDU 任务 {} 条（当前治理版本={}，待处理总数={}）",
                resumed.size(), current, waiting.size());
        return resumed.size();
    }

    private String review(NlpTask task) {
        NlpReviewDoc doc = reviewService.review(task);
        if ("PASSED".equals(doc.getStatus())) {
            return publish(task);
        }
        return doc.getStatus();
    }

    private String publish(NlpTask task) {
        try {
            String docId = publishService.publish(task);
            task.setMongoDocId(docId);
            task.setStatus(NlpTask.PUBLISHED);
            task.setPublishStatus("QUEUED");
            task.setUpdatedAt(LocalDateTime.now());
            taskRepository.save(task);
            return "PUBLISHED";
        } catch (NlpPublishService.PublishUnavailable e) {
            return markPublishPending(task, e.getMessage());
        }
    }

    private String markPublishPending(NlpTask task, String reason) {
        task.setPublishStatus("PENDING");
        task.setStatus(NlpTask.PUBLISH_PENDING);
        task.setLastError(reason == null ? null : reason.substring(0, Math.min(500, reason.length())));
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);
        return "PUBLISH_PENDING";
    }

    /** 测试任务：走同一套门禁/复核/保存，只是标记 TEST 且落在隔离数据集。 */
    public NlpTask createTestTask(String content, String sku) {
        NlpTask task = new NlpTask();
        String key = taskKey("test", "test-" + System.currentTimeMillis(), 0);
        task.setTaskKey(key);
        task.setGovVersion(0);
        task.setSource("test");
        task.setSourceCommentId("test-" + System.currentTimeMillis());
        task.setSku(sku);
        task.setContent(content);
        task.setPublishTime(LocalDateTime.now().toString().replace('T', ' '));
        task.setSourceKind("TEST");
        task.setStatus(NlpTask.PENDING);
        task.setCreatedAt(LocalDateTime.now());
        return taskRepository.save(task);
    }

    private Integer latestGovVersion() {
        String sql = "select max(gov_version) from " + properties.getGovDatabase() + "." + properties.getGovTable();
        try (Connection conn = hiveConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                int value = rs.getInt(1);
                return rs.wasNull() ? null : value;
            }
        } catch (Exception e) {
            throw new IllegalStateException("Hive 治理表不可读: " + e.getMessage(), e);
        }
        return null;
    }

    private Connection hiveConnection() throws Exception {
        Class.forName("org.apache.hive.jdbc.HiveDriver");
        return DriverManager.getConnection(properties.getHiveUrl(), "hive", "");
    }

    public static String taskKey(String source, String commentId, int govVersion) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest((source + "|" + commentId + "|" + govVersion).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public List<NlpTask> listPending() {
        return new ArrayList<>();
    }
}
