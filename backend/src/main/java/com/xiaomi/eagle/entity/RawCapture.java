package com.xiaomi.eagle.entity;
import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;
@Entity @Data
@Table(name="raw_capture",indexes={@Index(name="idx_raw_batch",columnList="batch_no"),@Index(name="idx_raw_status",columnList="status")})
public class RawCapture {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="batch_no",length=96) private String batchNo;
 private Long productId;
 // 原始/清洗正文与来源标识：库中已是 LONGTEXT（历史数据不能收窄），
 // 用 columnDefinition 固定下来；@Lob 在 Hibernate 6 + MySQL 上只是 tinytext(255B)。
 @Column(name="source_id",columnDefinition="LONGTEXT") private String sourceId;
 @Column(name="raw_content",columnDefinition="LONGTEXT") private String rawContent;
 @Column(name="cleaned_content",columnDefinition="LONGTEXT") private String cleanedContent;
 private Integer score;
 private LocalDateTime publishTime;
 private LocalDateTime capturedAt=LocalDateTime.now();
 private LocalDateTime cleanedAt;
 private Long commentId;
 private String cleaningVersion;
 @Column(name="status") private String status="PROCESSING";
 // 去重原因 / 命中的重复来源 ID：同样 LONGTEXT，避免长文本被截断后无法定位重复对。
 @Column(columnDefinition="LONGTEXT") private String reason;
 @Column(name="duplicate_source_id",columnDefinition="LONGTEXT") private String duplicateSourceId;
}
