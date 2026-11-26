package com.xiaomi.eagle.test.reviewimport;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.entity.ReviewImportRow;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.reviewimport.ReviewImportParser;
import com.xiaomi.eagle.reviewimport.ReviewImportService;
import jakarta.persistence.EntityManager;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评论导入验收：有效行、重复行、未知商品、非法日期四种行一次跑完。
 *
 * <p>断言的是「批次数量和错误原因」以及「重复上传不会重复写入」：
 * 这两件事是导入模块唯一不可退让的契约，页面上的数字都以此为真。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reviewimport;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "eagle.review-import.storage-dir=target/test-imports",
        "spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional
class ReviewImportServiceTest {

    @Autowired
    ReviewImportService service;
    @Autowired
    EntityManager em;
    @Autowired
    CommentRepository commentRepository;

    @BeforeEach
    void seed() {
        Product product = new Product();
        product.setTitle("演示护肤精华A");
        product.setSku("beauty-demo-0-a");
        em.persist(product);

        Comment existing = new Comment();
        existing.setPlatformCommentId("EXIST-1");
        existing.setContent("以前抓到的评论");
        existing.setSku("beauty-demo-0-a");
        existing.setSentiment(-1);
        existing.setPublishTime(LocalDateTime.of(2026, 10, 1, 10, 0));
        em.persist(existing);
        em.flush();
    }

    private MockMultipartFile workbook() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("导入");
            Row head = sheet.createRow(0);
            String[] headers = ReviewImportParser.templateHeaders();
            for (int i = 0; i < headers.length; i++) {
                head.createCell(i).setCellValue(headers[i]);
            }
            String[][] rows = {
                    {"OK-1", "包装破损，漏了一手", "beauty-demo-0-a", "2026-11-01 10:00:00", "1", "差评", "天猫"},
                    {"EXIST-1", "重复的来源标识", "beauty-demo-0-a", "2026-11-02 10:00:00", "2", "差评", "天猫"},
                    {"OK-2", "未知商品", "NOT-EXIST-SKU", "2026-11-03 10:00:00", "1", "差评", "京东"},
                    {"OK-3", "日期写错了", "beauty-demo-0-a", "2026年11月4日", "1", "差评", "京东"}
            };
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < rows[r].length; c++) {
                    row.createCell(c).setCellValue(rows[r][c]);
                }
            }
            wb.write(out);
        }
        return new MockMultipartFile("file", "reviews.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", out.toByteArray());
    }

    private String statusOf(List<ReviewImportRow> rows, String sourceId) {
        return rows.stream().filter(r -> sourceId.equals(r.getPlatformCommentId()))
                .findFirst().map(ReviewImportRow::getStatus).orElse("MISSING");
    }

    @Test
    void countsEachRowStatusAndImportsOnlyValidRows() throws Exception {
        ReviewImportBatch batch = service.create(workbook(), "天猫", "user", null);
        List<ReviewImportRow> rows = service.rows(batch.getId(), null);

        assertEquals(4, batch.getTotalRows());
        assertEquals(1, batch.getSuccessRows());
        assertEquals(1, batch.getDuplicateRows());
        assertEquals(2, batch.getFailedRows());
        assertEquals("PARTIAL", batch.getStatus());
        assertEquals("SUCCESS", statusOf(rows, "OK-1"));
        assertEquals("DUPLICATE", statusOf(rows, "EXIST-1"));
        assertEquals("FAILED", statusOf(rows, "OK-2"));
        assertEquals("FAILED", statusOf(rows, "OK-3"));
        assertTrue(rows.stream().anyMatch(r -> r.getReason() != null && r.getReason().contains("商品不存在")));
        assertTrue(rows.stream().anyMatch(r -> r.getReason() != null && r.getReason().contains("发表日期无法解析")));

        Comment imported = commentRepository.findByPlatformCommentIdIn(List.of("OK-1")).get(0);
        assertEquals(batch.getBatchNo(), imported.getBatchNo());
        assertEquals("天猫", batch.getPlatform());
        assertEquals("user", batch.getDatasetKey());
        assertNotNull(batch.getStoredPath());
    }

    @Test
    void reuploadDoesNotWriteSuccessfulRowsTwice() throws Exception {
        service.create(workbook(), "天猫", "user", null);
        ReviewImportBatch second = service.create(workbook(), "天猫", "user", null);

        assertEquals(0, second.getSuccessRows());
        assertEquals(2, second.getDuplicateRows());
        assertEquals(2, second.getFailedRows());
        // 重复上传没有新写入：2 行重复、2 行无效，属于部分可用而不是整批失败。
        assertEquals("PARTIAL", second.getStatus());
        assertEquals(2, commentRepository.findByPlatformCommentIdIn(List.of("OK-1", "EXIST-1")).size());
    }

    @Test
    void retryReusesOriginalBatchFileAndOnlyFailedRows() throws Exception {
        ReviewImportBatch first = service.create(workbook(), "天猫", "user", null);
        ReviewImportBatch retried = service.retry(first.getId());

        assertEquals(first.getId(), retried.getRetriedFromId());
        assertEquals(2, retried.getTotalRows());
        assertEquals(2, retried.getFailedRows());
        assertEquals(0, retried.getSuccessRows());
        assertEquals(0, retried.getDuplicateRows());
    }
}
