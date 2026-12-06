package com.xiaomi.eagle.report;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 微服务报告存储与交付装配：使用 RDB（MySQL/H2）与可选 OSS，无 MongoDB 直连耦合。
 */
@Configuration
public class ReportDeliveryConfig {

    @Bean
    @ConditionalOnMissingBean(ReportSnapshotDocStore.class)
    public ReportSnapshotDocStore rdbSnapshotDocStore(ReportSnapshotDocRepository repository) {
        return new RdbSnapshotDocStore(repository);
    }

    @Bean
    @ConditionalOnMissingBean(ReportObjectStorage.class)
    public ReportObjectStorage reportObjectStorage(ReportOssProperties properties) {
        return properties.isConfigured()
                ? new AliyunOssReportStorage(properties)
                : new DisabledObjectStorage(properties);
    }

    @Bean
    @ConditionalOnMissingBean(ReportFileCommitHook.class)
    public ReportFileCommitHook reportFileCommitHook() {
        return (file, token) -> {
        };
    }
}
