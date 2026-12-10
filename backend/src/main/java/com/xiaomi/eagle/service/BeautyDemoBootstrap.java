package com.xiaomi.eagle.service;

import com.xiaomi.eagle.config.BeautyDemoProperties;
import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 启动时导入美妆演示数据。导入期间业务状态为 IMPORTING，入口按数据就绪放行；
 * 失败会阻止启动，避免带着半包数据进入演示。
 */
@Slf4j
@Component
@Order(10)
@RequiredArgsConstructor
@ConditionalOnProperty(name = "eagle.beauty-demo.enabled", havingValue = "true")
public class BeautyDemoBootstrap implements ApplicationRunner {

    private final BeautyDemoImportService importService;
    private final BeautyDemoProperties properties;
    private final BusinessReadinessService readiness;
    private final DatasetVersionRepository datasetVersionRepository;
    private final CommentRepository commentRepository;

    @Override
    public void run(ApplicationArguments args) {
        log.info("美妆演示模式已开启，资源目录={}", properties.getResourceDir());
        readiness.markImporting("美妆演示数据导入中");
        try {
            importService.importIfNeeded();
            Optional<DatasetVersion> version = datasetVersionRepository.findFirstByCompletedTrueOrderByIdDesc();
            readiness.afterImport(version.map(DatasetVersion::getDatasetVersion).orElse("beauty-demo-unknown"),
                    commentRepository.count(),
                    version.map(DatasetVersion::getStartDate).orElse(java.time.LocalDate.now().minusDays(7)),
                    version.map(DatasetVersion::getEndDate).orElse(java.time.LocalDate.now()));
        } catch (RuntimeException e) {
            readiness.markFailed(e.getMessage());
            throw e;
        }
    }
}
