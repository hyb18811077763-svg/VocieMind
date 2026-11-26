package com.xiaomi.eagle.report;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.HttpMethod;
import com.aliyun.oss.OSSClient;
import com.aliyun.oss.common.comm.SignVersion;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.ResponseHeaderOverrides;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.net.URL;
import java.util.Date;

/**
 * 阿里云 OSS 实现：私有桶 + V4 签名 + 短期预签名 GET。
 *
 * <p>几个刻意的选择：
 * <ul>
 *   <li><b>V4 签名</b>：{@code SignVersion.V4} + 显式 region。V1 在部分地域已被拒绝，
 *       而且 V4 的预签名 URL 带更严格的过期控制；</li>
 *   <li><b>预签名而不是代理转发</b>：PDF 不走应用带宽，URL 5 分钟过期，
 *       inline/attachment 通过 {@code response-content-disposition} 在签名里固定，
 *       拿到 URL 的人改不了用途；</li>
 *   <li><b>不上传本地文件</b>：渲染结果本来就在内存里，直接 ByteArrayInputStream，
 *       避免临时文件在容器里残留；</li>
 *   <li><b>HEAD 校验</b>：状态写 READY 之前必须确认对象真的存在且大小一致。</li>
 * </ul>
 *
 * <p>密钥只来自配置（由环境变量注入），日志只打桶名与对象键，绝不打印密钥或签名串。
 */
@Slf4j
public class AliyunOssReportStorage implements ReportObjectStorage {

    private final ReportOssProperties properties;
    private volatile OSSClient client;

    public AliyunOssReportStorage(ReportOssProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean enabled() {
        return properties.isConfigured();
    }

    @Override
    public void put(String key, byte[] bytes, String contentType) {
        try {
            ObjectMetadata metadata = new ObjectMetadata();
            metadata.setContentLength(bytes.length);
            metadata.setContentType(contentType);
            // 私有对象：任何 CDN/浏览器都不得长期缓存，正文以版本为 immutable
            metadata.setCacheControl("private, max-age=0, no-store");
            // 对象本身标成 inline：iframe 预览依赖它；预签名覆盖头在 V4 下不稳定，不能当唯一手段
            metadata.setContentDisposition("inline");
            client().putObject(properties.getBucket(), key,
                    new ByteArrayInputStream(bytes), metadata);
        } catch (RuntimeException e) {
            throw new ReportStorageException(ReportStorageException.Kind.UPLOAD_FAILED,
                    "OSS 上传失败 key=" + key + " err=" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] get(String key) {
        try {
            try (var obj = client().getObject(properties.getBucket(), key)) {
                return obj.getObjectContent().readAllBytes();
            }
        } catch (Exception e) {
            throw new ReportStorageException(ReportStorageException.Kind.VERIFY_FAILED,
                    "OSS 读取失败 key=" + key + " err=" + e.getMessage(), e);
        }
    }

    @Override
    public boolean exists(String key) {
        try {
            return client().doesObjectExist(properties.getBucket(), key);
        } catch (RuntimeException e) {
            throw new ReportStorageException(ReportStorageException.Kind.VERIFY_FAILED,
                    "OSS HEAD 失败 key=" + key + " err=" + e.getMessage(), e);
        }
    }

    @Override
    public long size(String key) {
        try {
            return client().getObjectMetadata(properties.getBucket(), key).getContentLength();
        } catch (RuntimeException e) {
            log.warn("oss size failed key={} err={}", key, e.getMessage());
            return -1L;
        }
    }

    @Override
    public String presign(String key, String contentType, String contentDisposition, long seconds) {
        try {
            GeneratePresignedUrlRequest request = new GeneratePresignedUrlRequest(
                    properties.getBucket(), key, HttpMethod.GET);
            long ttl = seconds > 0 ? seconds : properties.getPresignSeconds();
            request.setExpiration(new Date(System.currentTimeMillis() + ttl * 1000L));
            // content-type 不放进签名：OSS 在「允许覆盖响应头」未开启时会直接拒绝
            // （400 InvalidRequest: Can not override response header on content-type），
            // 而上传时已把对象 metadata 设成 application/pdf。
            // 只有下载（attachment）才覆盖；预览走对象自身的 inline，避免 V4 覆盖头失效导致 iframe 变空白。
            if (contentDisposition != null && contentDisposition.toLowerCase().startsWith("attachment")) {
                ResponseHeaderOverrides overrides = new ResponseHeaderOverrides();
                overrides.setContentDisposition(contentDisposition);
                request.setResponseHeaders(overrides);
            }
            URL url = client().generatePresignedUrl(request);
            log.info("report file presigned bucket={} key={} ttl={}s", properties.getBucket(), key, ttl);
            return url.toString();
        } catch (RuntimeException e) {
            throw new ReportStorageException(ReportStorageException.Kind.VERIFY_FAILED,
                    "OSS 预签名失败 key=" + key + " err=" + e.getMessage(), e);
        }
    }

    @Override
    public String bucket() {
        return properties.getBucket();
    }

    private OSSClient client() {
        if (!properties.isConfigured()) {
            throw new ReportStorageException(ReportStorageException.Kind.NOT_CONFIGURED,
                    "报告文件存储未配置完整（bucket/region/endpoint/密钥）");
        }
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    ClientBuilderConfiguration conf = new ClientBuilderConfiguration();
                    conf.setSignatureVersion(SignVersion.V4);
                    conf.setConnectionTimeout(properties.getTimeoutMs());
                    conf.setSocketTimeout(properties.getTimeoutMs());
                    conf.setMaxErrorRetry(2);
                    OSSClient created = new OSSClient(properties.getEndpoint(),
                            properties.getAccessKeyId(), properties.getAccessKeySecret(), conf);
                    // V4 必须知道地域，否则签名域不对，预签名 URL 会被服务端判 403
                    created.setRegion(properties.getRegion());
                    client = created;
                }
            }
        }
        return client;
    }
}
