package com.xiaomi.eagle.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 接口文档：对应原项目「接口文档约定 / Swagger」 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI eagleOpenApi() {
        return new OpenAPI().info(new Info()
                .title("小米电商鹰眼监控系统 MVP API")
                .description("采集 -> 识别 -> 入库 -> 平台查询 -> 预警闭环")
                .version("1.0.0"));
    }
}
