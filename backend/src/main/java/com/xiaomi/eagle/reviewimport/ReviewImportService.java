package com.xiaomi.eagle.reviewimport;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.entity.ReviewImportRow;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import com.xiaomi.eagle.repository.ReviewImportRowRepository;
import com.xiaomi.eagle.service.RawComment;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.RecognitionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 评论导入：一次上传 = 一个批次 + 每行一条结果。
 *
 * <p>写入统一走 {@link RecognitionService#recognizeBatch}，与爬虫链路同一个清洗/标签/情感入口。
 * 这里只负责「表格 → RawComment」的翻译与逐行记账，不另写一套入库逻辑——两套入库逻辑
 * 迟早会在标签口径上分叉。
 *
 * <p>去重键是表格里的「平台评论ID」。它同时是识别服务判重的依据，所以重复上传时
 * 成功行不会被写第二遍，行记录会如实标成 DUPLICATE。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewImportService {

    private final ReviewImportBatchRepository batchRepository;
    private final ReviewImportRowRepository rowRepository;
    private final CommentRepository commentRepository;
    private final ProductRepository productRepository;
    private final RecognitionService recognitionService;
    private final BeautyDemoDatasetService datasetService;
    private final ReviewImportParser parser;

    @Value("${eagle.review-import.storage-dir:data/imports}")
    private String storageDir;

    /** 新建导入（新上传，或修正文件后的关联导入）。 */
    @Transactional
    public ReviewImportBatch create(MultipartFile file, String platform, String datasetKey,
                                    Long retriedFromId) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要导入的 .xlsx 文件");
        }
        String fileName = StringUtils.hasText(file.getOriginalFilename())
                ? file.getOriginalFilename() : "upload.xlsx";
        if (!fileName.toLowerCase().endsWith(".xlsx")) {
            throw new IllegalArgumentException("仅支持 .xlsx：请下载模板填写后上传（CSV 会丢失日期格式）");
        }
        String batchNo = "IMP-" + LocalDateTime.now().format(java.time.format.DateTimeFormatter
                .ofPattern("yyyyMMddHHmmss")) + "-" + UUID.randomUUID().toString().substring(0, 6);
        Path stored = store(fileName, batchNo, file.getInputStream());

        List<ReviewImportParser.ParsedRow> rows;
        try (InputStream in = Files.newInputStream(stored)) {
            rows = parser.parse(in, fileName);
        }
        ReviewImportBatch batch = new ReviewImportBatch();
        batch.setBatchNo(batchNo);
        batch.setFileName(fileName);
        batch.setStoredPath(stored.toString());
        batch.setPlatform(resolvePlatform(platform, rows));
        batch.setDatasetKey(StringUtils.hasText(datasetKey) ? datasetKey
                : (file.getOriginalFilename() != null && file.getOriginalFilename().contains("beauty-demo")
                ? "beauty-demo" : "user"));
        batch.setDatasetVersion(datasetVersion());
        batch.setRetriedFromId(retriedFromId);
        batchRepository.save(batch);
        return ingest(batch, rows);
    }

    /** 只重试原批次里失败的行（原文件已在盘上，不用再上传）。 */
    @Transactional
    public ReviewImportBatch retry(Long batchId) throws IOException {
        ReviewImportBatch origin = batchRepository.findById(batchId)
                .orElseThrow(() -> new IllegalArgumentException("导入批次不存在：" + batchId));
        if (!StringUtils.hasText(origin.getStoredPath()) || !Files.exists(Path.of(origin.getStoredPath()))) {
            throw new IllegalStateException("原文件已不存在，请重新上传修正后的表格");
        }
        Set<Integer> failedRows = new HashSet<>();
        for (ReviewImportRow row : rowRepository.findByBatchIdAndStatusOrderByRowNoAsc(batchId, "FAILED")) {
            failedRows.add(row.getRowNo());
        }
        if (failedRows.isEmpty()) {
            throw new IllegalStateException("该批次没有失败行，无需重试");
        }
        List<ReviewImportParser.ParsedRow> rows;
        try (InputStream in = Files.newInputStream(Path.of(origin.getStoredPath()))) {
            rows = parser.parse(in, origin.getFileName()).stream()
                    .filter(r -> failedRows.contains(r.rowNo()))
                    .toList();
        }
        ReviewImportBatch batch = new ReviewImportBatch();
        batch.setBatchNo("IMP-" + LocalDateTime.now().format(java.time.format.DateTimeFormatter
                .ofPattern("yyyyMMddHHmmss")) + "-R-" + UUID.randomUUID().toString().substring(0, 4));
        batch.setFileName(origin.getFileName());
        batch.setStoredPath(origin.getStoredPath());
        batch.setPlatform(origin.getPlatform());
        batch.setDatasetKey(origin.getDatasetKey());
        batch.setDatasetVersion(datasetVersion());
        batch.setRetriedFromId(origin.getId());
        batchRepository.save(batch);
        return ingest(batch, rows);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<ReviewImportBatch> list(int page, int size) {
        return batchRepository.findAllByOrderByIdDesc(
                org.springframework.data.domain.PageRequest.of(Math.max(0, page - 1), Math.min(100, Math.max(1, size))));
    }

    @Transactional(readOnly = true)
    public List<ReviewImportRow> rows(Long batchId, String status) {
        return StringUtils.hasText(status)
                ? rowRepository.findByBatchIdAndStatusOrderByRowNoAsc(batchId, status)
                : rowRepository.findByBatchIdOrderByRowNoAsc(batchId);
    }

    /** 导入结果的「打开原评论」：只读一条评论，供导入页面核对。 */
    @Transactional(readOnly = true)
    public java.util.Map<String, Object> comment(Long commentId) {
        Comment comment = commentRepository.findById(commentId)
                .orElseThrow(() -> new IllegalArgumentException("评论不存在：" + commentId));
        java.util.Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", comment.getId());
        map.put("platformCommentId", comment.getPlatformCommentId());
        map.put("sku", comment.getSku());
        map.put("content", comment.getContent());
        map.put("sentimentLabel", comment.getSentimentLabel());
        map.put("score", comment.getScore());
        map.put("publishTime", comment.getPublishTime());
        map.put("batchNo", comment.getBatchNo());
        map.put("source", comment.getSource());
        map.put("tags", comment.getTagPaths() == null ? List.of() : comment.getTagPaths());
        return map;
    }

    @Transactional(readOnly = true)
    public ReviewImportBatch detail(Long batchId) {
        return batchRepository.findById(batchId)
                .orElseThrow(() -> new IllegalArgumentException("导入批次不存在：" + batchId));
    }

    @Transactional(readOnly = true)
    public Path fileOf(Long batchId) {
        ReviewImportBatch batch = detail(batchId);
        Path path = Path.of(batch.getStoredPath());
        return Files.exists(path) ? path : null;
    }

    // ------------------------------------------------------------------ 内部

    private ReviewImportBatch ingest(ReviewImportBatch batch, List<ReviewImportParser.ParsedRow> parsed) {
        Map<String, Product> products = new HashMap<>();
        for (Product product : productRepository.findAll()) {
            if (StringUtils.hasText(product.getSku())) {
                products.putIfAbsent(product.getSku().trim(), product);
            }
        }
        Set<String> existingIds = new HashSet<>(commentRepository.findAllPlatformCommentIds());
        int success = 0, duplicate = 0, failed = 0;
        List<ReviewImportRow> rowEntities = new ArrayList<>();
        Map<String, ReviewImportRow> entityBySourceId = new HashMap<>();
        // 按商品分组：识别服务一次处理一个商品的原始评论，分组后清洗与标签规则才一致。
        Map<Long, List<ReviewImportParser.ParsedRow>> validByProduct = new LinkedHashMap<>();
        Map<Long, Product> productById = new HashMap<>();

        for (ReviewImportParser.ParsedRow row : parsed) {
            ReviewImportRow entity = new ReviewImportRow();
            entity.setBatchId(batch.getId());
            entity.setRowNo(row.rowNo());
            entity.setPlatformCommentId(row.platformCommentId());
            entity.setSku(row.sku());
            entity.setContentPreview(preview(row.content()));
            entity.setPublishTime(row.publishTime());
            String failure = row.error();
            if (failure == null && !existingIds.contains(row.platformCommentId())) {
                Product product = products.get(row.sku().trim());
                if (product == null) {
                    failure = "商品不存在：" + row.sku() + "（请先在基础配置里创建商品）";
                } else {
                    validByProduct.computeIfAbsent(product.getId(), k -> new ArrayList<>()).add(row);
                    productById.put(product.getId(), product);
                    entity.setStatus("PENDING");
                    rowEntities.add(entity);
                    entityBySourceId.put(row.platformCommentId(), entity);
                    continue;
                }
            } else if (failure == null) {
                entity.setStatus("DUPLICATE");
                entity.setReason("平台评论ID 已存在，跳过（去重键：来源标识 + 目标数据集）");
                duplicate++;
                rowEntities.add(entity);
                continue;
            }
            entity.setStatus("FAILED");
            entity.setReason(failure);
            failed++;
            rowEntities.add(entity);
        }

        // 有效行交给识别服务：一个商品一次调用，批次号贯穿清洗与标签。
        for (Map.Entry<Long, List<ReviewImportParser.ParsedRow>> entry : validByProduct.entrySet()) {
            Product product = productById.get(entry.getKey());
            List<ReviewImportParser.ParsedRow> rows = entry.getValue();
            List<RawComment> raws = rows.stream()
                    .map(r -> new RawComment(r.platformCommentId(), r.content(), r.score(),
                            r.publishTime(), Boolean.FALSE, r.sentiment()))
                    .toList();
            RecognitionService.RecognitionOutput output =
                    recognitionService.recognizeBatch(product, raws, batch.getBatchNo());
            Map<String, Long> insertedIds = new HashMap<>();
            for (Comment comment : commentRepository.findByPlatformCommentIdIn(
                    rows.stream().map(ReviewImportParser.ParsedRow::platformCommentId).toList())) {
                insertedIds.put(comment.getPlatformCommentId(), comment.getId());
            }
            for (ReviewImportParser.ParsedRow row : rows) {
                ReviewImportRow entity = entityBySourceId.get(row.platformCommentId());
                if (entity == null || !"PENDING".equals(entity.getStatus())) {
                    continue;
                }
                Long commentId = insertedIds.get(entity.getPlatformCommentId());
                if (commentId != null) {
                    entity.setStatus("SUCCESS");
                    entity.setCommentId(commentId);
                    success++;
                } else {
                    entity.setStatus("FAILED");
                    entity.setReason("识别未入库：" + String.join("；", output.failures().stream().limit(3).toList()));
                    failed++;
                }
            }
        }
        batch.setTotalRows(parsed.size());
        batch.setSuccessRows(success);
        batch.setDuplicateRows(duplicate);
        batch.setFailedRows(failed);
        // 状态只看「有没有可用的行」：全失败才是 FAILED；重复行是可预期的幂等结果，不算失败。
        batch.setStatus(failed == 0 ? "SUCCESS"
                : (parsed.isEmpty() || failed == parsed.size() ? "FAILED" : "PARTIAL"));
        batch.setFinishedAt(LocalDateTime.now());
        // 覆盖范围：取本批次解析出的行内发布时间最小/最大值，日报按目标日期找批次
        LocalDate coveredStart = parsed.stream().map(ReviewImportParser.ParsedRow::publishTime)
                .filter(java.util.Objects::nonNull).map(LocalDateTime::toLocalDate)
                .min(LocalDate::compareTo).orElse(null);
        LocalDate coveredEnd = parsed.stream().map(ReviewImportParser.ParsedRow::publishTime)
                .filter(java.util.Objects::nonNull).map(LocalDateTime::toLocalDate)
                .max(LocalDate::compareTo).orElse(null);
        batch.setCoveredStart(coveredStart);
        batch.setCoveredEnd(coveredEnd);
        batch.setMessage(success + " 行导入成功，" + duplicate + " 行重复， " + failed + " 行失败");
        batchRepository.save(batch);
        rowRepository.saveAll(rowEntities);
        return batch;
    }


    private String resolvePlatform(String platform, List<ReviewImportParser.ParsedRow> rows) {
        if (StringUtils.hasText(platform)) {
            return platform;
        }
        for (ReviewImportParser.ParsedRow row : rows) {
            if (StringUtils.hasText(row.platform())) {
                return row.platform();
            }
        }
        return "未知";
    }

    private String datasetVersion() {
        try {
            return datasetService.current().getDatasetVersion();
        } catch (RuntimeException e) {
            // 演示数据集未导入时用户导入仍然可用，只是没有版本号可记。
            return null;
        }
    }

    private Path store(String fileName, String batchNo, InputStream in) throws IOException {
        Path dir = Paths.get(storageDir).toAbsolutePath();
        Files.createDirectories(dir);
        String suffix = fileName.toLowerCase().endsWith(".xlsx") ? ".xlsx" : ".bin";
        Path target = dir.resolve(batchNo + suffix);
        Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    private String preview(String content) {
        if (content == null) {
            return null;
        }
        String clean = content.strip().replaceAll("[\\t\\r\\n ]+", " ");
        return clean.length() <= 300 ? clean : clean.substring(0, 300) + "…";
    }
}
