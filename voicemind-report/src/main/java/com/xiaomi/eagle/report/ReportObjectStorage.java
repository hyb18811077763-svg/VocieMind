package com.xiaomi.eagle.report;

/**
 * 报告对象存储端口（私有桶 + 短期预签名）。
 *
 * <p>为什么抽端口：文件任务的「上传成功但状态未提交」「对象已存在但库里没记」
 * 这两个坑必须能被测试重放，而不是只能等线上 OSS 出问题。渲染与状态机只依赖
 * 这个接口，真实实现走阿里云 OSS，测试用内存桩。
 */
public interface ReportObjectStorage {

    /** 是否已配置可用（未配置时文件任务不启用，在线报告照常）。 */
    boolean enabled();

    /** 上传对象；失败抛 {@link ReportStorageException}（调用方转 RETRY_WAIT）。 */
    void put(String key, byte[] bytes, String contentType);

    /** 对象是否存在（HEAD）。状态写 READY 之前必须为 true。 */
    boolean exists(String key);

    /** 对象字节数；不存在或取不到返回 -1。 */
    long size(String key);

    /**
     * 签发短期预签名 GET URL。
     *
     * @param contentDisposition 响应头：inline 预览 / attachment 下载
     * @param seconds            有效期（秒）
     */
    String presign(String key, String contentType, String contentDisposition, long seconds);

    /**
     * 读取对象内容（预览用）。
     *
     * <p>为什么需要它：V4 预签名对 response-content-disposition 的覆盖在部分桶上不生效，
     * 对象元数据也可能被历史版本写成 attachment，浏览器会直接下载而不是在 iframe 里渲染。
     * 由后端把字节转出去可以稳定控制响应头，也让「预览」不依赖对象元数据。
     */
    default byte[] get(String key) {
        return null;
    }

    /** 桶名（日志与排查用，不含任何密钥）。 */
    String bucket();
}
