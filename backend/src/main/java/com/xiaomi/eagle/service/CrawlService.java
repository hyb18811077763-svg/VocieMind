package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.CrawlTask;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.CrawlTaskRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 采集服务 —— 对应「采风工程提交任务 → 爬虫平台代理执行 → 回传落库」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CrawlService {

    private static final DateTimeFormatter NO = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final CrawlTaskRepository crawlTaskRepository;
    private final ProductRepository productRepository;
    private final RecognitionService recognitionService;
    private final MockCrawler mockCrawler;
    private final com.xiaomi.eagle.repository.CrawlBatchRepository batches;
    private final com.xiaomi.eagle.repository.AlertRecordRepository alerts;

    /** 提交采集任务。 */
    @Transactional
    public CrawlTask submit(String platform, String taskType, Long productId, String productTitle, String targetUrl) {
        CrawlTask task = new CrawlTask();
        task.setTaskNo("CF" + LocalDateTime.now().format(NO) + ThreadLocalRandom.current().nextInt(1000, 9999));
        task.setTaskType(taskType == null ? "COMMENT" : taskType);
        task.setPlatform(platform == null ? "京东" : platform);
        task.setTargetKey(productId == null ? null : String.valueOf(productId));
        task.setProductTitle(productTitle);
        task.setTargetUrl(targetUrl);
        task.setStatus("PENDING");
        task.setTotalCount(0);
        task.setSuccessCount(0);
        task.setFailCount(0);
        task.setCreatedAt(LocalDateTime.now());
        return crawlTaskRepository.save(task);
    }

    /**
     * 执行采集任务：抓取 → 识别 → 入库 → 索引。
     */
    public synchronized CrawlTask execute(Long id) {
        CrawlTask task = crawlTaskRepository.findById(id)
                .orElseThrow(() -> new com.xiaomi.eagle.common.BusinessException("采集任务不存在: " + id));
        if (!"PENDING".equals(task.getStatus())) throw new com.xiaomi.eagle.common.BusinessException("任务已执行，请新建任务以保留批次历史");
        if (!"COMMENT".equals(task.getTaskType())) throw new com.xiaomi.eagle.common.BusinessException("MVP仅支持模拟评论采集，不支持真实商品采集");
        com.xiaomi.eagle.entity.CrawlBatch batch = new com.xiaomi.eagle.entity.CrawlBatch();
        batch.setTaskId(id);batch.setBatchNo("B"+java.util.UUID.randomUUID().toString());batches.save(batch);
        task.setStatus("RUNNING");
        task.setStartedAt(LocalDateTime.now());
        crawlTaskRepository.save(task);

        try {
            Product product = null;
            if (task.getTargetKey() != null) {
                product = productRepository.findById(Long.valueOf(task.getTargetKey())).orElse(null);
            }
            if (product == null) {
                throw new com.xiaomi.eagle.common.BusinessException("指定商品不存在，不能回退采集其他商品");
            }
            if (product == null) {
                throw new com.xiaomi.eagle.common.BusinessException("没有可抓取的商品，请先维护商品数据");
            }
            int count = 30 + ThreadLocalRandom.current().nextInt(30);
            List<RawComment> raws = mockCrawler.fetch(task.getPlatform(), product, count);
            batch.setReadCount(raws.size());batches.save(batch);
            RecognitionService.RecognitionOutput out = recognitionService.recognizeBatch(product, raws, batch.getBatchNo());
            var counts = MonitoringRules.batch(out.total(),out.invalid(),out.duplicated(),out.cleanFailed(),0);
            batch.setValidatedCount(counts.validated());batch.setDeduplicatedCount(counts.deduplicated());batch.setCleanedCount(counts.cleaned());batch.setStoredCount(counts.stored());
            batch.setInvalidCount(out.invalid());batch.setDuplicateCount(out.duplicated());batch.setCleanFailedCount(out.cleanFailed());batch.setWriteFailedCount(0);
            batch.setFailureDetails(String.join("\n",out.failures()));batch.setStatus(counts.failed()>0?"PARTIAL":"SUCCESS");

            task.setTotalCount(out.total());
            task.setSuccessCount(out.inserted());
            task.setFailCount(out.invalid()+out.cleanFailed());
            task.setStatus(batch.getStatus());
            task.setMessage("模拟采集：读取"+out.total()+"，去重"+out.duplicated()+"，入库"+out.inserted()+"，失败"+counts.failed());
        } catch (Exception e) {
            log.error("采集任务执行失败", e);
            task.setStatus("FAILED");
            task.setMessage("失败原因: " + e.getMessage());
            batch.setStatus("FAILED");batch.setFailureDetails(e.getMessage());
            com.xiaomi.eagle.entity.AlertRecord alert=new com.xiaomi.eagle.entity.AlertRecord();
            alert.setAlertType("DATA_TASK");alert.setDimension("TASK");alert.setTargetName(task.getTaskNo());alert.setMetricName("采集失败");alert.setLevel("HIGH");alert.setMessage(task.getMessage());
            alert.setFactSnapshot("任务="+id+"；批次="+batch.getBatchNo()+"；来源=MOCK；失败="+e.getMessage());alert.setRuleSnapshot("任务执行异常即记录；不声称真实平台采集");alerts.save(alert);
        }
        batch.setFinishedAt(LocalDateTime.now());batches.save(batch);
        task.setFinishedAt(LocalDateTime.now());
        return crawlTaskRepository.save(task);
    }

    /** 任务列表。 */
    @Transactional(readOnly = true)
    public Page<ViewModels.CrawlTaskView> page(int page, int size) {
        Page<CrawlTask> result = crawlTaskRepository.findAll(
                PageRequest.of(Math.max(page - 1, 0), Math.min(Math.max(size, 1), 100),
                        Sort.by(Sort.Direction.DESC, "createdAt")));
        return result.map(this::toView);
    }

    /** 任务详情。 */
    @Transactional(readOnly = true)
    public CrawlTask get(Long id) {
        return crawlTaskRepository.findById(id)
                .orElseThrow(() -> new com.xiaomi.eagle.common.BusinessException("采集任务不存在: " + id));
    }

    private ViewModels.CrawlTaskView toView(CrawlTask t) {
        return ViewModels.CrawlTaskView.builder()
                .id(t.getId()).taskNo(t.getTaskNo()).taskType(t.getTaskType()).platform(t.getPlatform())
                .targetUrl(t.getTargetUrl()).targetKey(t.getTargetKey()).productTitle(t.getProductTitle())
                .status(t.getStatus()).totalCount(t.getTotalCount()).successCount(t.getSuccessCount())
                .failCount(t.getFailCount()).message(t.getMessage())
                .createdAt(t.getCreatedAt()).startedAt(t.getStartedAt()).finishedAt(t.getFinishedAt())
                .build();
    }
}
