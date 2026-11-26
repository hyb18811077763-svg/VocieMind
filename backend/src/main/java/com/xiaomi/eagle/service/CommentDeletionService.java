package com.xiaomi.eagle.service;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评论删除入口：关系库删档与索引 tombstone 在同一个事务里发生。
 *
 * <p>删除必须走这里，不要直接调 {@code commentRepository.delete}：只删库会让 ES 继续返回已删除的评论，
 * 搜索、聚合和证据都会「复活」旧数据。事件进 Outbox 后由同步 worker 写 tombstone，重复删除可重放，
 * 迟到的旧更新也不会把已删除文档顶回来（{@code external_gte} 按版本拒绝）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CommentDeletionService {

    private final CommentRepository commentRepository;
    private final CommentTagRepository commentTagRepository;
    private final ReviewImportBatchRepository batchRepository;
    private final ReviewSyncService reviewSync;

    /** 删除单条评论：搜索、详情、聚合同时消失。 */
    @Transactional
    public Map<String, Object> deleteOne(long commentId) {
        Comment comment = commentRepository.findById(commentId)
                .orElseThrow(() -> new IllegalArgumentException("评论不存在：" + commentId));
        return remove(comment);
    }

    /** 导入批次回滚：整批评论一起删档并逐条写 tombstone。 */
    @Transactional
    public Map<String, Object> deleteBatch(String batchNo) {
        if (batchNo == null || batchNo.isBlank()) {
            throw new IllegalArgumentException("缺少批次号");
        }
        List<Comment> comments = commentRepository.findByBatchNo(batchNo);
        List<Long> removed = new ArrayList<>();
        for (Comment comment : comments) {
            remove(comment);
            removed.add(comment.getId());
        }
        log.info("评论批次回滚 batch={} deleted={}", batchNo, removed.size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("batchNo", batchNo);
        result.put("deleted", removed.size());
        result.put("commentIds", removed);
        return result;
    }

    /** 批次号来自批次主键时的便捷入口（页面按 id 操作）。 */
    @Transactional
    public Map<String, Object> deleteBatchById(long batchId) {
        ReviewImportBatch batch = batchRepository.findById(batchId)
                .orElseThrow(() -> new IllegalArgumentException("批次不存在：" + batchId));
        return deleteBatch(batch.getBatchNo());
    }

    private Map<String, Object> remove(Comment comment) {
        long id = comment.getId();
        String datasetKey = reviewSync.resolveDatasetKey(comment, null);
        LocalDateTime publishTime = comment.getPublishTime();
        LocalDate bizDate = publishTime == null ? null : publishTime.toLocalDate();
        commentTagRepository.deleteByCommentId(id);
        commentRepository.delete(comment);
        // 同一事务：删档成功事件才存在；回滚则一起消失，不会出现「库里有、索引没有 tombstone」
        reviewSync.recordDelete(id, datasetKey, bizDate);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("commentId", id);
        result.put("datasetKey", datasetKey);
        result.put("bizDate", bizDate == null ? null : bizDate.toString());
        return result;
    }
}
