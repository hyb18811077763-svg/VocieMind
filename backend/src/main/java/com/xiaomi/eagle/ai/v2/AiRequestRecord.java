package com.xiaomi.eagle.ai.v2;

import java.time.Instant;

/**
 * 一次 V2 请求的持久记录。
 *
 * <p>不可变字段（归属/会话/请求/摘要）只在创建时写一次；可变字段全部 volatile，
 * 状态迁移必须走 store 的条件更新，不允许调用方在内存里直接改状态后再存回去。
 *
 * <p>唯一约束是 {@code (owner_hash, request_id)}：同一 requestId 在不同会话重试属于
 * 「复用凭据」而不是幂等，必须 409；同一会话内 requestId 也自然唯一。
 */
public final class AiRequestRecord {

    private String id;
    private String ownerHash;
    private String sessionId;
    private String requestId;
    private String question;
    private String locale;
    private String digest;
    private String businessDate;
    private String sku;
    private String datasetKey;
    private String contextJson;
    private String routeHintJson;
    private String draftId;
    private Long draftVersion;
    private Instant createdAt;

    private volatile String status = AiRequestStatus.PENDING.name();
    private volatile String errorCode;
    private volatile String reason;
    private volatile String snapshotVersion;
    private volatile String answerJson;
    private volatile Integer modelCalls;
    private volatile Integer toolCalls;
    private volatile int attempts;
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
    /** 领取该请求的进程身份；每次进程启动生成，空表示旧版本/未领取。 */
    private volatile String workerId;
    /** 执行租约到期时间；只有该 worker 在此时间前可以续租与提交终态。 */
    private volatile Instant leaseExpiresAt;

    public AiRequestRecord() {
    }

    public AiRequestRecord copy() {
        AiRequestRecord copy = new AiRequestRecord();
        copy.id = id;
        copy.ownerHash = ownerHash;
        copy.sessionId = sessionId;
        copy.requestId = requestId;
        copy.question = question;
        copy.locale = locale;
        copy.digest = digest;
        copy.businessDate = businessDate;
        copy.sku = sku;
        copy.datasetKey = datasetKey;
        copy.contextJson = contextJson;
        copy.routeHintJson = routeHintJson;
        copy.draftId = draftId;
        copy.draftVersion = draftVersion;
        copy.createdAt = createdAt;
        copy.status = status;
        copy.errorCode = errorCode;
        copy.reason = reason;
        copy.snapshotVersion = snapshotVersion;
        copy.answerJson = answerJson;
        copy.modelCalls = modelCalls;
        copy.toolCalls = toolCalls;
        copy.attempts = attempts;
        copy.startedAt = startedAt;
        copy.finishedAt = finishedAt;
        copy.workerId = workerId;
        copy.leaseExpiresAt = leaseExpiresAt;
        return copy;
    }

    public boolean active() {
        return AiRequestStatus.isActive(status);
    }

    public boolean terminal() {
        return AiRequestStatus.isTerminal(status);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOwnerHash() {
        return ownerHash;
    }

    public void setOwnerHash(String ownerHash) {
        this.ownerHash = ownerHash;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public String getLocale() {
        return locale;
    }

    public void setLocale(String locale) {
        this.locale = locale;
    }

    public String getDigest() {
        return digest;
    }

    public void setDigest(String digest) {
        this.digest = digest;
    }

    public String getBusinessDate() {
        return businessDate;
    }

    public void setBusinessDate(String businessDate) {
        this.businessDate = businessDate;
    }

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    public String getDatasetKey() {
        return datasetKey;
    }

    public void setDatasetKey(String datasetKey) {
        this.datasetKey = datasetKey;
    }

    public String getContextJson() {
        return contextJson;
    }

    public void setContextJson(String contextJson) {
        this.contextJson = contextJson;
    }

    public String getRouteHintJson() {
        return routeHintJson;
    }

    public void setRouteHintJson(String routeHintJson) {
        this.routeHintJson = routeHintJson;
    }

    public String getDraftId() {
        return draftId;
    }

    public void setDraftId(String draftId) {
        this.draftId = draftId;
    }

    public Long getDraftVersion() {
        return draftVersion;
    }

    public void setDraftVersion(Long draftVersion) {
        this.draftVersion = draftVersion;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getSnapshotVersion() {
        return snapshotVersion;
    }

    public void setSnapshotVersion(String snapshotVersion) {
        this.snapshotVersion = snapshotVersion;
    }

    public String getAnswerJson() {
        return answerJson;
    }

    public void setAnswerJson(String answerJson) {
        this.answerJson = answerJson;
    }

    public Integer getModelCalls() {
        return modelCalls;
    }

    public void setModelCalls(Integer modelCalls) {
        this.modelCalls = modelCalls;
    }

    public Integer getToolCalls() {
        return toolCalls;
    }

    public void setToolCalls(Integer toolCalls) {
        this.toolCalls = toolCalls;
    }

    public int getAttempts() {
        return attempts;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }
}
