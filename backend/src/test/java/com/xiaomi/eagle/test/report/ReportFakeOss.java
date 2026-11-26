package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportFile;
import com.xiaomi.eagle.report.ReportFileCommitHook;
import com.xiaomi.eagle.report.ReportObjectStorage;
import com.xiaomi.eagle.report.ReportStorageException;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用对象存储桩：内存 Map 模拟私有桶，绝不连真 OSS。
 *
 * <p>关键在于它能制造「上传成功但状态没提交」：{@link FakeCommitHook} 在最终 READY 写入前
 * 抛异常，正好复现线上 OSS 已写、MySQL 事务回滚的那一刻。第二次执行必须只补状态、不再上传。
 */
public final class ReportFakeOss {

    private ReportFakeOss() {
    }

    public static class FakeStorage implements ReportObjectStorage {

        public final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        public final AtomicInteger puts = new AtomicInteger();
        public final AtomicBoolean enabled = new AtomicBoolean(true);

        @Override
        public boolean enabled() {
            return enabled.get();
        }

        @Override
        public void put(String key, byte[] bytes, String contentType) {
            if (!enabled.get()) {
                throw new ReportStorageException(ReportStorageException.Kind.NOT_CONFIGURED, "stub disabled");
            }
            puts.incrementAndGet();
            objects.put(key, bytes.clone());
        }

        @Override
        public boolean exists(String key) {
            return objects.containsKey(key);
        }

        @Override
        public long size(String key) {
            byte[] bytes = objects.get(key);
            return bytes == null ? -1 : bytes.length;
        }

        /** 预览走的是后端字节代理，桩必须能读回来，否则预览用例只会看到「文件内容为空」。 */
        @Override
        public byte[] get(String key) {
            byte[] bytes = objects.get(key);
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public String presign(String key, String contentType, String contentDisposition, long seconds) {
            if (!enabled.get()) {
                throw new ReportStorageException(ReportStorageException.Kind.NOT_CONFIGURED, "stub disabled");
            }
            // 与真实 OSS 一致：用途写进签名前先 URL 编码，否则 URL 里出现空格/引号就不是合法 URI
            return "https://voicemind-stub.oss-cn-beijing.aliyuncs.com/" + key
                    + "?x-oss-signature=stub&x-oss-expires=" + seconds
                    + "&response-content-type=" + java.net.URLEncoder.encode(contentType,
                    java.nio.charset.StandardCharsets.UTF_8)
                    + "&response-content-disposition=" + java.net.URLEncoder.encode(contentDisposition,
                    java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public String bucket() {
            return "voicemind-stub";
        }
    }

    /** 在最终状态提交前触发一次失败，模拟「OSS 写完、MySQL 事务没提交」。 */
    public static class FakeCommitHook implements ReportFileCommitHook {

        public final AtomicBoolean failNext = new AtomicBoolean(false);
        public final AtomicInteger calls = new AtomicInteger();

        @Override
        public void beforeCommit(ReportFile file, String executionToken) {
            calls.incrementAndGet();
            if (failNext.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated: OSS uploaded but DB commit failed");
            }
        }
    }

    @TestConfiguration
    public static class Config {

        @Bean
        @Primary
        public FakeStorage fakeReportStorage() {
            return new FakeStorage();
        }

        @Bean
        @Primary
        public FakeCommitHook fakeReportCommitHook() {
            return new FakeCommitHook();
        }
    }
}