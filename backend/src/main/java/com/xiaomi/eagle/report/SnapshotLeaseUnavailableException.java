package com.xiaomi.eagle.report;

/**
 * Analytics DataSnapshot 租约未获确认异常：触发前未写入任何 PUBLISHED 版本或 Outbox。
 */
public class SnapshotLeaseUnavailableException extends RuntimeException {

    private final String snapshotId;
    private final String reportVersionId;

    public SnapshotLeaseUnavailableException(String snapshotId, String reportVersionId, String message) {
        super(message);
        this.snapshotId = snapshotId;
        this.reportVersionId = reportVersionId;
    }

    public SnapshotLeaseUnavailableException(String snapshotId, String reportVersionId, String message, Throwable cause) {
        super(message, cause);
        this.snapshotId = snapshotId;
        this.reportVersionId = reportVersionId;
    }

    public String getSnapshotId() {
        return snapshotId;
    }

    public String getReportVersionId() {
        return reportVersionId;
    }
}
