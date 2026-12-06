package com.xiaomi.eagle.report;

/**
 * 对象存储失败：区分「未配置」与「上传/核验失败」，让文件任务走不同分支。
 *
 * <p>未配置不是错误而是功能未开启（接口返回 NOT_CONFIGURED）；
 * 上传失败是可重试的临时故障（RETRY_WAIT），绝不能把文件标成 READY。
 */
public class ReportStorageException extends RuntimeException {

    public enum Kind {
        NOT_CONFIGURED,
        UPLOAD_FAILED,
        VERIFY_FAILED
    }

    private final Kind kind;

    public ReportStorageException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public ReportStorageException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind getKind() {
        return kind;
    }

    public boolean retryable() {
        return kind != Kind.NOT_CONFIGURED;
    }
}
