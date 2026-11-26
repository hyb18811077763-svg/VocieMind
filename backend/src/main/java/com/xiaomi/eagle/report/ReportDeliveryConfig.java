package com.xiaomi.eagle.report;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 报告交付相关 Bean 的装配。
 *
 * <p>两处「按部署形态二选一」：
 * <ul>
 *   <li>快照文档：MongoDB（生产）或关系库兜底（本地/测试），语义一致；</li>
 *   <li>对象存储：配置齐全走阿里云 OSS，否则给占位实现——不配置也要能启动、能看在线报告。</li>
 * </ul>
 */
@Configuration
public class ReportDeliveryConfig {

    @Bean
    @ConditionalOnProperty(name = "eagle.report.body-store", havingValue = "mongo")
    public ReportSnapshotDocStore mongoSnapshotDocStore(ReportProperties properties) {
        return new MongoSnapshotDocStore(properties.getMongodbUri(), properties.getMongodbDatabase(),
                "report_snapshots");
    }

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

    /** 生产为空实现；测试用 @Primary 的假实现重放「对象已上传但状态未提交」。 */
    @Bean
    @ConditionalOnMissingBean(ReportFileCommitHook.class)
    public ReportFileCommitHook reportFileCommitHook() {
        return (file, token) -> {
        };
    }
}
