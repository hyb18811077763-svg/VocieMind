package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;

import java.util.List;

/** 造投影测试数据的 builder（23 个参数的 record 手写构造太容易错位）。 */
public final class ProjectionFixtures {

    public static Builder doc(String officialKey) {
        return new Builder(officialKey);
    }

    public static final class Builder {
        private final String key;
        private String datasetKey = "ds:美妆:official";
        private String industry = "美妆";
        private String source = "douyin";
        private String platformCommentId;
        private String batchNo = "B20261125";
        private String sku = "SKU-1";
        private String content = "官方结论：质地细腻，回购";
        private String publishTime = "2026-11-20 10:00:00";
        private long publishEpochMs;
        private String bizDate = "2026-11-20";
        private int sentiment = 2;
        private String sentimentLabel = "好评";
        private Integer score = 88;
        private List<OfficialNlpDtos.TagItem> tags = List.of(
                new OfficialNlpDtos.TagItem("肤感", 1, "POSITIVE", "产品/肤感"));
        private int govVersion = 3;
        private int resultVersion = 1;
        private String payloadHash = "hash-1";
        private String ingestBatchId = "ING-1";
        private String state = OfficialProjectionStates.PENDING;
        private String taskId;
        private long version = 1000L;
        private Long commentId;
        private int attempts;
        private String lastError;
        private Long nextAttemptAt;
        private String claimId;
        private Long leaseUntil;
        private Long projectedAt;
        private Long esVersion;
        private boolean stale;
        private String mqMsgId;
        private Long dispatchedAt;
        private boolean retryable = true;
        private String sendClaimId;
        private Long sendLeaseUntil;
        private Long sendVersion;
        private String sendToken;

        private Builder(String key) {
            this.key = key;
            this.platformCommentId = "off:" + (key.startsWith("off:") ? key.substring(4) : key);
            this.taskId = key + ":v1";
        }

        public Builder dataset(String v) { this.datasetKey = v; return this; }
        public Builder platformCommentId(String v) { this.platformCommentId = v; return this; }
        public Builder tags(List<OfficialNlpDtos.TagItem> v) { this.tags = v; return this; }
        public Builder content(String v) { this.content = v; return this; }
        public Builder publishTime(String v) { this.publishTime = v; return this; }
        public Builder sku(String v) { this.sku = v; return this; }
        public Builder publishEpochMs(long v) { this.publishEpochMs = v; return this; }
        public Builder bizDate(String v) { this.bizDate = v; return this; }
        public Builder payloadHash(String v) { this.payloadHash = v; return this; }
        public Builder resultVersion(int v) { this.resultVersion = v; return this; }
        public Builder state(String v) { this.state = v; return this; }
        public Builder taskId(String v) { this.taskId = v; return this; }
        public Builder version(long v) { this.version = v; return this; }
        public Builder commentId(Long v) { this.commentId = v; return this; }
        public Builder attempts(int v) { this.attempts = v; return this; }
        public Builder lastError(String v) { this.lastError = v; return this; }
        public Builder nextAttemptAt(Long v) { this.nextAttemptAt = v; return this; }
        public Builder claimId(String v) { this.claimId = v; return this; }
        public Builder leaseUntil(Long v) { this.leaseUntil = v; return this; }
        public Builder esVersion(Long v) { this.esVersion = v; return this; }
        public Builder stale(boolean v) { this.stale = v; return this; }
        public Builder mqMsgId(String v) { this.mqMsgId = v; return this; }
        public Builder dispatchedAt(Long v) { this.dispatchedAt = v; return this; }
        public Builder retryable(boolean v) { this.retryable = v; return this; }
        public Builder sendClaimId(String v) { this.sendClaimId = v; return this; }
        public Builder sendLeaseUntil(Long v) { this.sendLeaseUntil = v; return this; }
        public Builder sendVersion(Long v) { this.sendVersion = v; return this; }
        public Builder sendToken(String v) { this.sendToken = v; return this; }

        public OfficialProjectionTask build() {
            OfficialProjectionTask.SyncTask task = OfficialProjectionTask.SyncTask.builder()
                    .taskId(taskId)
                    .state(state)
                    .version(version)
                    .commentId(commentId)
                    .attempts(attempts)
                    .lastError(lastError)
                    .nextAttemptAt(nextAttemptAt)
                    .leaseOwner(claimId)
                    .leaseUntil(leaseUntil)
                    .claimId(claimId)
                    .projectedAt(projectedAt)
                    .esVersion(esVersion)
                    .stale(stale)
                    .mqMsgId(mqMsgId)
                    .dispatchedAt(dispatchedAt)
                    .retryable(retryable)
                    .sendClaimId(sendClaimId)
                    .sendLeaseUntil(sendLeaseUntil)
                    .sendVersion(sendVersion)
                    .sendToken(sendToken)
                    .build();
            return new OfficialProjectionTask(key, datasetKey, industry, source, "c-" + key, platformCommentId,
                    batchNo, sku, content, publishTime, publishEpochMs, bizDate, sentiment, sentimentLabel,
                    "OK", score, tags, govVersion, resultVersion, payloadHash, ingestBatchId,
                    "2026-11-25T09:00:00", task);
        }
    }
}
