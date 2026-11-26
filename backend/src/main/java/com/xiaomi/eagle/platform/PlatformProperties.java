package com.xiaomi.eagle.platform;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 平台最小接入配置：只保留清洗库只读探测，AI 配置统一收敛在 eagle.ai。
 * 数据库密码只从环境变量注入，不把密钥写进仓库。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.platform")
public class PlatformProperties {

    private CleanedDb cleanedDb = new CleanedDb();

    @Data
    public static class CleanedDb {
        /** 为 false 时不探测 MySQL，现有演示不受影响 */
        private boolean enabled = true;
        private String url;
        private String username = "root";
        /** 只从 EAGLE_PLATFORM_DB_PASSWORD 读取 */
        private String password = "";
        /**
         * 看板统计取数来源：h2（默认，现有演示库） / mysql（只读清洗库 product_psi_acc）。
         * 默认 h2，绝不悄悄改口径；mysql 读失败时接口直接报错，不静默退回。
         */
        private String statsSource = "h2";
    }

}
