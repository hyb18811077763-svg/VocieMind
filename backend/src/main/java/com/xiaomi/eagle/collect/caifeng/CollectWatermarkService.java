package com.xiaomi.eagle.collect.caifeng;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 覆盖记录与连续水位的写入方。
 *
 * <p>两个入口都发生在「任务终态」这个事务里（{@link CollectTerminalService}），所以
 * 「任务判成功」和「水位前进」要么一起生效，要么一起回滚——不存在任务成功了水位却没动，
 * 或者水位动了其实任务没成功。
 *
 * <p>失败只把覆盖记录标成 GAP（缺口），水位一动不动。缺口补齐之前调度再跑多少轮，
 * 这一天都会作为「待人工补偿」被跳过，而不是被重新抓一遍。
 */
@Service
@RequiredArgsConstructor
public class CollectWatermarkService {

    private final CollectCoverageRepository coverages;
    private final CollectWatermarkRepository watermarks;
    private final CollectTaskRepository tasks;
    private final CollectArchiveRepository archives;

    /**
     * 建水位行（幂等）：约定起点的前一天。
     *
     * <p>独立事务：并发建行时撞唯一键的那个整笔回滚，不会把调用方的事务污染成 rollback-only。
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void ensureWatermark(String scopeKey, String platform, Long productId, String taskType,
                                LocalDate base) {
        if (watermarks.findByScopeKey(scopeKey).isPresent()) {
            return;
        }
        CollectWatermark wm = new CollectWatermark();
        wm.setScopeKey(scopeKey);
        wm.setPlatform(platform);
        wm.setProductId(productId);
        wm.setTaskType(taskType);
        wm.setWatermarkDate(base.minusDays(1));
        wm.setUpdatedAt(LocalDateTime.now());
        watermarks.saveAndFlush(wm);
    }

    /**
     * 任务终态时登记覆盖情况。
     *
     * @param comments 实际归档条数；成功但为零时记为 COMPLETE_EMPTY（零记录也是完整覆盖的证据）
     */
    @Transactional
    public void onTaskFinished(CollectTask task, boolean success, int comments, String note) {
        List<CollectCoverage> rows = coverages.findByTaskId(task.getId());
        if (rows.isEmpty()) {
            // 手工直提（没有走范围规划）的任务不参与水位：它没有 scope/日期语义
            return;
        }
        for (CollectCoverage cover : rows) {
            if (success) {
                cover.setStatus(comments > 0 ? CollectCoverage.COMPLETE : CollectCoverage.COMPLETE_EMPTY);
                cover.setVerifiedAt(LocalDateTime.now());
                cover.setNote(comments > 0 ? null : "抓取完成，当日零记录（空归档已核对）");
            } else {
                cover.setStatus(CollectCoverage.GAP);
                cover.setNote(note);
            }
            coverages.save(cover);
            if (success) {
                advance(cover.getScopeKey());
            }
        }
    }

    /** 补偿受理时把缺口改回「已排队」，避免补偿还没跑完又被规划器当成缺口重复建任务。 */
    @Transactional
    public void onTaskRequeued(Long taskId) {
        for (CollectCoverage cover : coverages.findByTaskId(taskId)) {
            cover.setStatus(CollectCoverage.PLANNED);
            cover.setNote("人工补偿已受理，等待重新执行");
            coverages.save(cover);
        }
    }

    /**
     * 连续推进水位：从当前水位往后逐个业务日看，直到遇到非完整覆盖的日期为止。
     *
     * <p>先锁水位行再算：并发两个任务同一天成功时，只有一个在推进，另一个读到的已是新值。
     */
    @Transactional
    public LocalDate advance(String scopeKey) {
        Optional<CollectWatermark> locked = watermarks.lockByScopeKey(scopeKey);
        if (locked.isEmpty()) {
            return null;
        }
        CollectWatermark wm = locked.get();
        LocalDate cursor = wm.getWatermarkDate();
        while (true) {
            LocalDate next = cursor.plusDays(1);
            Optional<CollectCoverage> cover = coverages.findByScopeKeyAndBizDate(scopeKey, next);
            if (cover.isEmpty() || !cover.get().complete()) {
                break;
            }
            cursor = next;
        }
        if (!cursor.equals(wm.getWatermarkDate())) {
            wm.setWatermarkDate(cursor);
            wm.setUpdatedAt(LocalDateTime.now());
            watermarks.save(wm);
        }
        return cursor;
    }

    /**
     * 历史回填：只认「有归档证据且确认完整覆盖」的日期。
     *
     * <p>为什么不直接看任务状态：任务成功只说明员工抓完了，归档台账核对通过才说明 Hive 里有
     * 完整的一份。没有 VERIFIED 归档的日期一律不认，水位就停在那里——宁可停，不可假装覆盖。
     */
    @Transactional
    public int rebuildFromEvidence(String scopeKey, LocalDate from, LocalDate to) {
        CollectWatermark wm = watermarks.findByScopeKey(scopeKey).orElse(null);
        if (wm == null) {
            return 0;
        }
        int filled = 0;
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            if (coverages.findByScopeKeyAndBizDate(scopeKey, day).isPresent()) {
                continue;
            }
            List<CollectTask> dayTasks = tasks.findByScopeKeyAndBizDateOrderByIdAsc(scopeKey, day);
            int verified = 0;
            for (CollectTask task : dayTasks) {
                boolean hasVerifiedArchive = archives.findByTaskId(task.getId()).stream()
                        .anyMatch(a -> "VERIFIED".equals(a.getStatus()));
                if (hasVerifiedArchive) {
                    verified += Math.max(task.getArchivedComments() == null ? 0 : task.getArchivedComments(), 0);
                }
            }
            if (verified > 0) {
                CollectCoverage cover = new CollectCoverage();
                cover.setScopeKey(scopeKey);
                cover.setPlatform(wm.getPlatform());
                cover.setProductId(wm.getProductId());
                cover.setTaskType(wm.getTaskType());
                cover.setBizDate(day);
                cover.setTaskId(dayTasks.isEmpty() ? null : dayTasks.get(0).getId());
                cover.setStatus(CollectCoverage.COMPLETE);
                cover.setPlannedAt(LocalDateTime.now());
                cover.setVerifiedAt(LocalDateTime.now());
                cover.setNote("历史回填：归档台账 VERIFIED，共 " + verified + " 条");
                coverages.save(cover);
                filled++;
            }
        }
        advance(scopeKey);
        return filled;
    }

    /** 某批次每天的覆盖情况（批次详情展示用）。 */
    public List<CollectCoverage> coverageOfBatch(Long batchId) {
        return coverages.findByBatchIdOrderByBizDateAsc(batchId);
    }
}
