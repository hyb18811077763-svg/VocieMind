package com.xiaomi.eagle.report;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 报告文件任务：一个已发布版本一份 PDF。
 *
 * <p>为什么独立成表而不是在 {@link ReportVersion} 上加几列：
 * <ul>
 *   <li>PDF 渲染/上传会失败、会重试，状态机和在线正文发布解耦，互不影响；</li>
 *   <li>唯一键 {@code report_version_id + file_type} 让「重复种任务」天然幂等；</li>
 *   <li>{@code execution_token} 是执行栅栏：所有终态写入都以它为条件，
 *       旧执行者迟到返回更新 0 行，不能覆盖已 READY 的对象。</li>
 * </ul>
 */
@Getter
@Setter
@Entity
@Table(name = "report_file",
        uniqueConstraints = @UniqueConstraint(name = "uk_report_file_version_type",
                columnNames = {"report_version_id", "file_type"}),
        indexes = @Index(name = "idx_report_file_due", columnList = "state,next_attempt_at,lease_until"))
public class ReportFile {

    public static final String PDF = "PDF";

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String READY = "READY";
    public static final String FAILED = "FAILED";
    public static final String RETRY_WAIT = "RETRY_WAIT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "report_version_id", nullable = false)
    private Long reportVersionId;

    @Column(name = "file_type", nullable = false, length = 16)
    private String fileType = PDF;

    @Column(name = "template_version", nullable = false, length = 32)
    private String templateVersion = "report-pdf-v1";

    /** PENDING / RUNNING / READY / FAILED / RETRY_WAIT */
    @Column(nullable = false, length = 16)
    private String state = PENDING;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts = 5;

    @Column(name = "lease_until")
    private LocalDateTime leaseUntil;

    @Column(name = "execution_token", length = 64)
    private String executionToken;

    /** 已上传候选对象：上传成功但状态没提交时留在这里，下次核验存在就直接 READY。 */
    @Column(name = "candidate_object_key", length = 512)
    private String candidateObjectKey;

    /** 已确认可读的对象键：只有 READY 才写，旧文件不会被覆盖。 */
    @Column(name = "object_key", length = 512)
    private String objectKey;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(length = 64)
    private String sha256;

    @Column(name = "page_count")
    private Integer pageCount;

    @Column(name = "fail_reason", length = 500)
    private String failReason;

    @Column(name = "error_code", length = 32)
    private String errorCode;

    @Column(name = "next_attempt_at")
    private LocalDateTime nextAttemptAt;

    /** 人工补偿留痕。 */
    @Column(length = 64)
    private String operator;

    @Column(length = 255)
    private String reason;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
