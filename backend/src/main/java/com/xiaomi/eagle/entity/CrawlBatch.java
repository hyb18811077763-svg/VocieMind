package com.xiaomi.eagle.entity;
import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;
@Entity @Data @Table(name="ops_crawl_batch")
public class CrawlBatch {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY)private Long id;
 private Long taskId;
 private String batchNo;
 private String status="RUNNING";
 private String sourceType="MOCK";
 private Integer readCount;
 private Integer validatedCount;
 private Integer deduplicatedCount;
 private Integer cleanedCount;
 private Integer storedCount;
 private Integer invalidCount;
 private Integer duplicateCount;
 private Integer cleanFailedCount;
 private Integer writeFailedCount;
 // 逐条失败明细（JSON 数组）：必须 LONGTEXT，@Lob 在 MySQL 上是 tinytext(255B)，一批失败就装不下。
 @Column(name="failure_details",columnDefinition="LONGTEXT") private String failureDetails;
 private LocalDateTime startedAt=LocalDateTime.now();
 private LocalDateTime finishedAt;
}
