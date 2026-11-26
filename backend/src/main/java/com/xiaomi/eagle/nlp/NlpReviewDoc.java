package com.xiaomi.eagle.nlp;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/** 复核文档：DeepSeek 或人工的结论按版本保留，旧的结论不覆盖，审计可回看。 */
@Data
@Entity
@Table(name = "nlp_review_doc")
public class NlpReviewDoc {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_key", nullable = false, length = 160)
    private String taskKey;
    @Column(name = "doc_version", nullable = false)
    private Integer docVersion = 1;
    @Column(nullable = false, length = 24)
    private String status;
    /** DEEPSEEK / HUMAN / TEST */
    @Column(name = "source_kind", nullable = false, length = 20)
    private String sourceKind;
    @Column(name = "doc_json", nullable = false, columnDefinition = "LONGTEXT")
    private String docJson;
    @Column(length = 60)
    private String model;
    @Column(name = "prompt_version", length = 40)
    private String promptVersion;
    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();
    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();
}
