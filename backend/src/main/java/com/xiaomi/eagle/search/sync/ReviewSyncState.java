package com.xiaomi.eagle.search.sync;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** 回填进度：一条记录代表一次「历史评论 → 索引」的搬运。 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "review_index_state")
public class ReviewSyncState {

    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "index_name", nullable = false, length = 128)
    private String indexName;

    @Column(name = "dataset_key", length = 64)
    private String datasetKey;

    /** 已完成搬运的最大评论 ID（游标）。 */
    @Column(name = "cursor_id", nullable = false)
    private Long cursorId = 0L;

    @Column(name = "max_id", nullable = false)
    private Long maxId = 0L;

    @Column(nullable = false)
    private Long indexed = 0L;

    @Column(nullable = false)
    private Long failed = 0L;

    @Column(nullable = false, length = 16)
    private String status = RUNNING;

    @Column(length = 400)
    private String message;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();
}
