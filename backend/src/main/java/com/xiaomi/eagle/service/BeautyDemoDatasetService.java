package com.xiaomi.eagle.service;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.Utf8Text;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 演示数据集查询：日期范围、默认扫描日和接口视图。
 */
@Service
public class BeautyDemoDatasetService {

    private final DatasetVersionRepository datasetVersionRepository;
    private final CommentRepository commentRepository;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final TagRepository tagRepository;

    private final com.xiaomi.eagle.repository.ReviewImportBatchRepository importBatches;

    public BeautyDemoDatasetService(DatasetVersionRepository versions, CommentRepository comments,
            ProductRepository products, CategoryRepository categories, TagRepository tags) {
        this(versions, comments, products, categories, tags, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BeautyDemoDatasetService(DatasetVersionRepository versions, CommentRepository comments,
            ProductRepository products, CategoryRepository categories, TagRepository tags,
            com.xiaomi.eagle.repository.ReviewImportBatchRepository importBatches) {
        this.datasetVersionRepository=versions; this.commentRepository=comments;
        this.productRepository=products; this.categoryRepository=categories; this.tagRepository=tags;
        this.importBatches=importBatches;
    }

    /** ① 使用当前数据集自己的完成批次确定日期，不能拿旧演示版本的日期卡住新数据。 */
    @Transactional(readOnly = true)
    public ViewModels.DatasetView currentForDataset(String datasetKey) {
        ViewModels.DatasetView view = current();
        if (datasetKey == null || importBatches == null) return view;
        var batches = importBatches.findByDatasetKeyAndStatusIn(datasetKey, java.util.List.of("SUCCESS", "PARTIAL"));
        LocalDate from = batches.stream().map(com.xiaomi.eagle.entity.ReviewImportBatch::getCoveredStart)
                .filter(java.util.Objects::nonNull).min(LocalDate::compareTo).orElse(null);
        LocalDate to = batches.stream().map(com.xiaomi.eagle.entity.ReviewImportBatch::getCoveredEnd)
                .filter(java.util.Objects::nonNull).max(LocalDate::compareTo).orElse(null);
        if (from != null && to != null) {
            view.setStartDate(from);view.setEndDate(to);
            view.setDefaultStartDate(from);view.setDefaultEndDate(to);view.setDefaultScanDate(defaultScanDate(to));
            view.setSimulated(datasetKey.endsWith(":demo"));
            batches.stream().map(com.xiaomi.eagle.entity.ReviewImportBatch::getDatasetVersion)
                    .filter(java.util.Objects::nonNull).sorted().reduce((a,b)->b).ifPresent(view::setDatasetVersion);
        }
        return view;
    }

    @Transactional(readOnly = true)
    public ViewModels.DatasetView current() {
        DatasetVersion version = datasetVersionRepository.findFirstByCompletedTrueOrderByIdDesc()
                .orElseThrow(() -> new BusinessException("演示数据集尚未导入完成"));
        LocalDate start = version.getStartDate();
        LocalDate end = version.getEndDate();
        if (start == null || end == null) {
            LocalDate[] range = commentDateRange();
            start = range[0];
            end = range[1];
        }
        LocalDate defaultStart = start;
        LocalDate defaultEnd = end;
        if (start != null && end != null && start.plusDays(29).isBefore(end)) {
            defaultStart = end.minusDays(29);
        }
        return ViewModels.DatasetView.builder()
                // 行业名可能来自历史导入（库内存的就是乱码）或旧连接：读出来先修，别让乱码传染 scopeKey
                .industry(Utf8Text.repair(version.getIndustry()))
                .simulated(Boolean.TRUE.equals(version.getSimulated()))
                .datasetVersion(version.getDatasetVersion())
                .commentCount(nz(version.getCommentCount(), commentRepository.count()))
                .productCount(nz(version.getProductCount(), productRepository.count()))
                .categoryCount(nz(version.getCategoryCount(), categoryRepository.count()))
                .tagCount(nz(version.getTagCount(), tagRepository.count()))
                .startDate(start)
                .endDate(end)
                .defaultStartDate(defaultStart)
                .defaultEndDate(defaultEnd)
                .defaultScanDate(defaultScanDate(end))
                .completed(true)
                .build();
    }

    /**
     * 不晚于上海昨天的最后一个有数据日。
     * 若没有任何不晚于昨天的数据日，则回退为数据集最后一天（扫描接口仍会拒绝当天/未来）。
     */
    public LocalDate defaultScanDate(LocalDate lastDataDay) {
        LocalDate yesterday = LocalDate.now(BeautyDemoImportService.SHANGHAI).minusDays(1);
        if (lastDataDay == null) {
            return yesterday;
        }
        return lastDataDay.isAfter(yesterday) ? yesterday : lastDataDay;
    }

    public LocalDate[] commentDateRange() {
        LocalDate start = commentRepository.findFirstByPublishTimeNotNullOrderByPublishTimeAsc()
                .map(Comment::getPublishTime).map(LocalDateTime::toLocalDate).orElse(null);
        LocalDate end = commentRepository.findFirstByPublishTimeNotNullOrderByPublishTimeDesc()
                .map(Comment::getPublishTime).map(LocalDateTime::toLocalDate).orElse(null);
        return new LocalDate[]{start, end};
    }

    private long nz(Long v, long fallback) {
        return v == null ? fallback : v;
    }
}
