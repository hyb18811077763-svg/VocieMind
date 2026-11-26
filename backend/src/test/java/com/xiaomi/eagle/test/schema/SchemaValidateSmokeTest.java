package com.xiaomi.eagle.test.schema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 真实 MySQL（mysql 语义）下的 {@code ddl-auto=validate} 冒烟。
 *
 * <p>它只证明一件事：<b>实体映射与线上表结构完全一致，Spring 上下文能在 validate 下起来</b>。
 * 一旦有人在长文本列上把 {@code columnDefinition = "LONGTEXT"} 改回 {@code @Lob}
 * （Hibernate 6 在 MySQL 方言上会映射成 TINYTEXT，上限 255 字节），或者漏跑
 * {@code db/20261126-schema-align.sql}，这里就会抛 {@code SchemaManagementException}，
 * 而不是等到线上写库时才发现「Data too long for column」。
 *
 * <p>默认跳过：CI/本机通常没有 MySQL，这类测试不能拖累常规构建。要跑就显式打开，
 * 连接参数全部从系统属性/环境变量注入，<b>口令不写进代码也不打进日志</b>：
 * <pre>
 *   export EAGLE_SCHEMA_DB_URL='jdbc:mysql://127.0.0.1:13306/voicemind_v3?useUnicode=true&amp;characterEncoding=UTF-8&amp;serverTimezone=Asia/Shanghai&amp;useSSL=false&amp;allowPublicKeyRetrieval=true'
 *   export EAGLE_SCHEMA_DB_USERNAME=root
 *   export EAGLE_SCHEMA_DB_PASSWORD=***        # 从密钥库/环境注入，不要提交
 *   mvn -o test -Dtest=SchemaValidateSmokeTest -Deagle.schema.validate=true
 * </pre>
 *
 * <p>注意：本测试不会执行任何 DDL（validate 只读信息模式），迁移脚本由 DBA/发布脚本执行。
 */
@EnabledIfSystemProperty(named = "eagle.schema.validate", matches = "true")
@SpringBootTest(properties = {
        // 与 application-mysql.yml 对齐：MySQLDialect + validate，但不写死连接串
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.datasource.url=${EAGLE_SCHEMA_DB_URL:jdbc:mysql://127.0.0.1:3306/eagle?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true}",
        "spring.datasource.username=${EAGLE_SCHEMA_DB_USERNAME:root}",
        "spring.datasource.password=${EAGLE_SCHEMA_DB_PASSWORD:}",
        // 冒烟只关心 schema：关掉所有会在启动/定时阶段访问外部系统的开关
        "eagle.beauty-demo.enabled=false",
        "eagle.seed.enabled=false",
        "eagle.collect.v3.enabled=false",
        "eagle.collect.v3.consumers-enabled=false",
        "eagle.nlp.enabled=false",
        "eagle.nlp.official.enabled=false",
        "eagle.report.enabled=false",
        "eagle.report.scheduler-enabled=false",
        "eagle.search.es.enabled=false",
        "eagle.ai.demo-monitor-enabled=false",
        "eagle.alert.auto-scan=false",
        "eagle.nacos.enabled=false",
        "spring.h2.console.enabled=false"
})
class SchemaValidateSmokeTest {

    /**
     * 方法体故意为空：这个测试的断言就是「上下文加载成功」。
     * Hibernate 的 SchemaValidator 在上下文刷新阶段就把所有列不一致汇总成
     * SchemaManagementException 抛出，能走到这里即代表零不一致。
     */
    @Test
    void contextLoadsWithValidate() {
    }
}
