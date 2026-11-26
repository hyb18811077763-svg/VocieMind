package com.xiaomi.eagle.collect.caifeng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 批次汇总：所有任务到终态后按任务聚合为 SUCCESS / PARTIAL / FAILED。
 *
 * <p>两种调用方式，语义不同，别混用：
 * <ul>
 *   <li>{@link #refresh} 自带 REQUIRES_NEW：提交批次后单独补一次汇总，任务终态不会因汇总失败回滚；</li>
 *   <li>{@link #aggregateInTransaction} 不新开事务：终态写入与批次收尾必须同一个提交边界，
 *       否则会出现「任务成功了、批次却停在 RUNNING」。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectBatchAggregator {

    private final CollectBatchRepository batches;
    private final CollectTaskRepository tasks;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void refresh(Long batchId) {
        aggregate(batchId);
    }

    /**
     * 在调用方事务里汇总。
     *
     * <p>终态写入路径必须走这里：汇总与「改任务终态、写后继事件」同提交，
     * 消费者确认消息时批次已经是最终状态。
     */
    public void aggregateInTransaction(Long batchId) {
        aggregate(batchId);
    }

    private void aggregate(Long batchId) {
        CollectBatch batch = batches.findById(batchId).orElse(null);
        if (batch == null) {
            log.warn("批次不存在，跳过汇总: {}", batchId);
            return;
        }
        List<CollectTask> all = tasks.findByBatchIdOrderByIdAsc(batchId);
        List<Long> ok = new ArrayList<>();
        List<Long> bad = new ArrayList<>();
        int pending = 0;
        for (CollectTask t : all) {
            switch (t.getStatus()) {
                case "SUCCESS", "PARTIAL" -> ok.add(t.getId());
                case "FAILED", "BLOCKED" -> bad.add(t.getId());
                default -> pending++;
            }
        }
        batch.setTotalTasks(all.size());
        batch.setSuccessTasks(ok.size());
        batch.setFailedTasks(bad.size());
        if (pending > 0) {
            // 还有任务在跑：继续展示进度，不宣布终态
            batch.setStatus(ok.isEmpty() && bad.isEmpty() ? "PENDING" : "RUNNING");
            batch.setFinishedAt(null);
        } else {
            if (bad.isEmpty()) {
                batch.setStatus("SUCCESS");
                batch.setMessage("全部 " + all.size() + " 个任务成功，成功任务=" + ids(ok));
            } else if (ok.isEmpty()) {
                batch.setStatus("FAILED");
                batch.setMessage("全部 " + all.size() + " 个任务失败，失败任务=" + ids(bad));
            } else {
                batch.setStatus("PARTIAL");
                batch.setMessage("部分成功：成功任务=" + ids(ok) + "；失败任务=" + ids(bad));
            }
            batch.setFinishedAt(LocalDateTime.now());
        }
        batches.save(batch);
    }

    private static String ids(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
    }
}
