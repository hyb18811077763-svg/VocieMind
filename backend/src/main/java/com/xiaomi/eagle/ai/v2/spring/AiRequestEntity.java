package com.xiaomi.eagle.ai.v2.spring;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * V2 请求的数据库事实（唯一事实来源，不在内存里维护第二份状态）。
 *
 * <p>唯一约束 (owner_hash, request_id) 是幂等的最后一道防线；状态迁移靠条件 UPDATE，
 * 不允许「读出来改完再整体 save」——那会把取消覆盖回成功。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_v2_request",
        uniqueConstraints = @UniqueConstraint(name = "uk_ai_v2_request",
                columnNames = {"owner_hash", "request_id"}),
        indexes = {
                @Index(name = "idx_ai_v2_session", columnList = "owner_hash,session_id"),
                @Index(name = "idx_ai_v2_status", columnList = "status"),
                @Index(name = "idx_ai_v2_status_lease", columnList = "status,lease_expires_at")
        })
public class AiRequestEntity {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "owner_hash", length = 64, nullable = false)
    private String ownerHash;

    @Column(name = "session_id", length = 36, nullable = false)
    private String sessionId;

    @Column(name = "request_id", length = 64, nullable = false)
    private String requestId;

    /**
     * 用户问题。必须 TEXT，不能写 length = 2000（varchar）：多行长问题会被截断，
     * 且 ai_v2_route_draft.question 与它是同源副本，两边必须同宽。
     * 列类型见 db/20261126-schema-align.sql；validate 会按 columnDefinition 比对列类型。
     */
    @Column(columnDefinition = "TEXT", nullable = false)
    private String question;

    @Column(length = 16)
    private String locale;

    @Column(length = 64)
    private String digest;

    @Column(name = "business_date", length = 10)
    private String businessDate;

    @Column(length = 80)
    private String sku;

    @Column(name = "dataset_key", length = 160)
    private String datasetKey;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "context_json", columnDefinition = "LONGTEXT")
    private String contextJson;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "route_hint_json", columnDefinition = "LONGTEXT")
    private String routeHintJson;

    @Column(name = "draft_id", length = 36)
    private String draftId;

    @Column(name = "draft_version")
    private Long draftVersion;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(length = 16, nullable = false)
    private String status;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @Column(length = 500)
    private String reason;

    @Column(name = "snapshot_version", length = 96)
    private String snapshotVersion;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "answer_json", columnDefinition = "LONGTEXT")
    private String answerJson;

    @Column(name = "model_calls")
    private Integer modelCalls;

    @Column(name = "tool_calls")
    private Integer toolCalls;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    /** 执行者身份：每次进程启动生成，不能被新进程复用。 */
    @Column(name = "worker_id", length = 64)
    private String workerId;

    /** 执行租约到期时间；数据库时钟为准。 */
    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;
}
