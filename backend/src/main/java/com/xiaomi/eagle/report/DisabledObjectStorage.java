package com.xiaomi.eagle.report;

/**
 * 未配置 OSS 时的占位实现：文件任务不启用，在线报告与正文不受影响。
 *
 * <p>这里刻意不抛启动异常：演示环境没有 OSS 也要能跑通「生成日报 → 看正文」，
 * 只是文件接口返回 NOT_CONFIGURED，前端据此隐藏下载按钮。
 */
public class DisabledObjectStorage implements ReportObjectStorage {

    private final ReportOssProperties properties;

    public DisabledObjectStorage(ReportOssProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public void put(String key, byte[] bytes, String contentType) {
        throw notConfigured();
    }

    @Override
    public boolean exists(String key) {
        return false;
    }

    @Override
    public long size(String key) {
        return -1L;
    }

    @Override
    public String presign(String key, String contentType, String contentDisposition, long seconds) {
        throw notConfigured();
    }

    @Override
    public String bucket() {
        return properties.getBucket();
    }

    private ReportStorageException notConfigured() {
        return new ReportStorageException(ReportStorageException.Kind.NOT_CONFIGURED,
                "报告文件存储未配置（eagle.report.oss.enabled / bucket / region / endpoint / 密钥），"
                        + "PDF 文件任务不启用，在线报告不受影响");
    }
}
