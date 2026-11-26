package com.xiaomi.eagle.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 美妆演示模式开关。
 *
 * <p>开启后使用独立 H2 库导入 classpath 中的美妆模拟数据，并关闭旧种子、采集调度、自动识别和预警自动扫描。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "eagle.beauty-demo")
public class BeautyDemoProperties {

    /** 是否启用美妆演示模式 */
    private boolean enabled = true;

    /** 资源目录（classpath 相对路径） */
    private String resourceDir = "demo/beauty";
}
