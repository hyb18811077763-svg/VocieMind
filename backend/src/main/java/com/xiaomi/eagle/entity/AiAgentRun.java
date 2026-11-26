package com.xiaomi.eagle.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.Data;

import java.time.Instant;

/**
 * 单次 AI 运行：幂等键是 (ownerHash, requestId)，终态只能写一次。
 * 只存摘要和引用，不落模型思维链、不落密钥、不存工具大块原文。
 */
@Data
@Entity
@Table(name = "ai_agent_run", uniqueConstraints = @UniqueConstraint(name = "uk_ai_run",
        columnNames = {"owner_hash", "request_id"}))
public class AiAgentRun {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "conversation_id", length = 36)
    private String conversationId;

    @Column(name = "owner_hash", length = 64, nullable = false)
    private String ownerHash;

    @Column(name = "request_id", length = 64, nullable = false)
    private String requestId;

    @Column(name = "request_hash", length = 64)
    private String requestHash;

    @Column(length = 16, nullable = false)
    private String state;

    @Column(length = 32)
    private String provider;

    @Column(length = 64)
    private String model;

    @Column(name = "prompt_version", length = 32)
    private String promptVersion;

    @Column(name = "dataset_version", length = 64)
    private String datasetVersion;

    /** 提示词/运行参数的声明版本（Nacos 里的 version 字段），旧行为空。 */
    @Column(name = "prompt_declared_version", length = 64)
    private String promptDeclaredVersion;

    @Column(name = "runtime_declared_version", length = 64)
    private String runtimeDeclaredVersion;

    /** 内容哈希：证明本请求实际用了哪份内容，旧行为空。 */
    @Column(name = "prompt_content_hash", length = 64)
    private String promptContentHash;

    @Column(name = "runtime_content_hash", length = 64)
    private String runtimeContentHash;

    /** 来源：LOCAL / NACOS_CLIENT，两段用 / 连接。 */
    @Column(name = "config_source", length = 32)
    private String configSource;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "elapsed_ms")
    private Long elapsedMs;

    @Column(name = "model_calls")
    private Integer modelCalls;

    @Column(name = "tool_calls")
    private Integer toolCalls;

    @Column(name = "input_tokens")
    private Integer inputTokens;

    @Column(name = "output_tokens")
    private Integer outputTokens;

    @Column(name = "fallback_reason", length = 255)
    private String fallbackReason;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "answer_json", columnDefinition = "LONGTEXT")
    private String answerJson;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "tool_trace_json", columnDefinition = "LONGTEXT")
    private String toolTraceJson;

    @Version
    private long version;
}
