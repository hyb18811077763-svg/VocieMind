package com.xiaomi.eagle;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 小米电商鹰眼监控系统 - MVP 启动类
 *
 * <p>对应原项目「数据准备 + 数据使用」两阶段架构：
 * 采集(采风) -> 识别(茉莉/韭葱) -> 结果入库(开放接口 + MQ) -> 平台使用(鹰眼平台) -> 预警闭环
 */
@EnableAsync
@EnableCaching
@EnableScheduling
@SpringBootApplication
public class EagleApplication {

    public static void main(String[] args) {
        SpringApplication.run(EagleApplication.class, args);
    }
}
