package com.xiaomi.eagle.service;

import com.xiaomi.eagle.config.BeautyDemoProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时导入美妆演示数据。失败会阻止启动，避免带着半包数据进入演示。
 */
@Slf4j
@Component
@Order(10)
@RequiredArgsConstructor
@ConditionalOnProperty(name = "eagle.beauty-demo.enabled", havingValue = "true")
public class BeautyDemoBootstrap implements ApplicationRunner {

    private final BeautyDemoImportService importService;
    private final BeautyDemoProperties properties;

    @Override
    public void run(ApplicationArguments args) {
        log.info("美妆演示模式已开启，资源目录={}", properties.getResourceDir());
        importService.importIfNeeded();
    }
}
