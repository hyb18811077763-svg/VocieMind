package com.xiaomi.eagle.reviewimport;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.entity.ReviewImportRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 数据管理 → 评论导入。
 *
 * <p>接口保持「一次上传、一份批次、一张明细表」的直白形态：前端只需要列表 + 详情 + 重试，
 * 不需要理解识别服务的分批逻辑。
 */
@Tag(name = "09-评论导入", description = "Excel 模板、批次导入、逐行错误与重试")
@RestController
@RequestMapping("/api/review-imports")
@RequiredArgsConstructor
public class ReviewImportController {

    private final ReviewImportService service;
    private final com.xiaomi.eagle.service.CommentDeletionService deletionService;
    private final com.xiaomi.eagle.security.AdminGuard adminGuard;

    @Operation(summary = "导入批次列表")
    @GetMapping
    public ApiResponse<PageResult<Map<String, Object>>> list(@RequestParam(defaultValue = "1") int page,
                                                             @RequestParam(defaultValue = "20") int size) {
        var result = service.list(page, size);
        return ApiResponse.ok(PageResult.of(result, ReviewImportController::view));
    }

    @Operation(summary = "批次详情（含逐行结果）")
    @GetMapping("/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable Long id,
                                                   @RequestParam(required = false) String status) {
        ReviewImportBatch batch = service.detail(id);
        List<ReviewImportRow> rows = service.rows(id, status);
        return ApiResponse.ok(Map.of(
                "batch", view(batch),
                "rows", rows.stream().map(ReviewImportController::rowView).toList()));
    }

    @Operation(summary = "上传导入（multipart：file/platform/datasetKey）")
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> upload(@RequestParam("file") MultipartFile file,
                                                   @RequestParam(required = false) String platform,
                                                   @RequestParam(required = false) String datasetKey)
            throws IOException {
        ReviewImportBatch batch = service.create(file, platform, datasetKey, null);
        return ApiResponse.ok(Map.of("batch", view(batch)));
    }

    @Operation(summary = "重试失败行（沿用原批次文件）")
    @PostMapping("/{id}/retry")
    public ApiResponse<Map<String, Object>> retry(@PathVariable Long id) throws IOException {
        return ApiResponse.ok(Map.of("batch", view(service.retry(id))));
    }

    @Operation(summary = "回滚批次：删除该批评论，并逐条写索引删除事件")
    @PostMapping("/{id}/rollback")
    public ApiResponse<Map<String, Object>> rollback(
            @PathVariable Long id,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        String who = adminGuard.require(token, operator, "回滚导入批次");
        Map<String, Object> out = new java.util.LinkedHashMap<>(deletionService.deleteBatchById(id));
        out.put("operator", who);
        out.put("operatedAt", java.time.LocalDateTime.now().toString());
        return ApiResponse.ok(out);
    }

    @Operation(summary = "查看导入的原评论")
    @GetMapping("/comments/{commentId}")
    public ApiResponse<Map<String, Object>> comment(@PathVariable Long commentId) {
        return ApiResponse.ok(service.comment(commentId));
    }

    @Operation(summary = "下载原文件")
    @GetMapping("/{id}/file")
    public ResponseEntity<Resource> file(@PathVariable Long id) {
        Path path = service.fileOf(id);
        if (path == null) {
            return ResponseEntity.notFound().build();
        }
        ReviewImportBatch batch = service.detail(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + batch.getBatchNo() + ".xlsx\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(path));
    }

    @Operation(summary = "下载 Excel 模板")
    @GetMapping("/template")
    public ResponseEntity<Resource> template() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("评论导入");
            CellStyle header = workbook.createCellStyle();
            Font font = workbook.createFont();
            font.setBold(true);
            header.setFont(font);
            Row head = sheet.createRow(0);
            String[] columns = ReviewImportParser.templateHeaders();
            for (int i = 0; i < columns.length; i++) {
                Cell cell = head.createCell(i);
                cell.setCellValue(columns[i]);
                cell.setCellStyle(header);
                sheet.setColumnWidth(i, i == 1 ? 45 * 256 : 20 * 256);
            }
            int rowIndex = 1;
            for (String[] values : ReviewImportParser.templateRows()) {
                Row row = sheet.createRow(rowIndex++);
                for (int i = 0; i < values.length; i++) {
                    row.createCell(i).setCellValue(values[i]);
                }
            }
            workbook.write(out);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"review-import-template.xlsx\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new ByteArrayResource(out.toByteArray()));
    }

    static Map<String, Object> view(ReviewImportBatch batch) {
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("id", batch.getId());
        map.put("batchNo", batch.getBatchNo());
        map.put("fileName", batch.getFileName());
        map.put("platform", batch.getPlatform());
        map.put("datasetKey", batch.getDatasetKey());
        map.put("datasetVersion", batch.getDatasetVersion());
        map.put("status", batch.getStatus());
        map.put("totalRows", batch.getTotalRows());
        map.put("successRows", batch.getSuccessRows());
        map.put("duplicateRows", batch.getDuplicateRows());
        map.put("failedRows", batch.getFailedRows());
        map.put("retriedFromId", batch.getRetriedFromId());
        map.put("message", batch.getMessage());
        map.put("createdAt", batch.getCreatedAt());
        map.put("finishedAt", batch.getFinishedAt());
        return map;
    }

    static Map<String, Object> rowView(ReviewImportRow row) {
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("rowNo", row.getRowNo());
        map.put("platformCommentId", row.getPlatformCommentId());
        map.put("sku", row.getSku());
        map.put("contentPreview", row.getContentPreview());
        map.put("publishTime", row.getPublishTime());
        map.put("status", row.getStatus());
        map.put("reason", row.getReason());
        map.put("commentId", row.getCommentId());
        return map;
    }
}
