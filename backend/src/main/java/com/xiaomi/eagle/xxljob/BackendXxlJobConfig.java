package com.xiaomi.eagle.xxljob;

import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Backend 微服务 XXL-JOB 2.4.1 执行器配置（默认关闭，开启 {@code voicemind.xxljob.enabled=true} 后接管采集扫描与正式投影对账）。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "voicemind.xxljob", name = "enabled", havingValue = "true")
public class BackendXxlJobConfig {

    @Bean
    public XxlJobSpringExecutor backendXxlJobExecutor(
            @Value("${voicemind.xxljob.admin-addresses:http://127.0.0.1:18088/xxl-job-admin}") String adminAddresses,
            @Value("${voicemind.xxljob.access-token:voicemind-xxl-token-20261206}") String accessToken,
            @Value("${voicemind.xxljob.appname:voicemind-backend-executor}") String appname,
            @Value("${voicemind.xxljob.address:http://host.docker.internal:9991/}") String address,
            @Value("${voicemind.xxljob.ip:}") String ip,
            @Value("${voicemind.xxljob.port:9991}") int port,
            @Value("${voicemind.xxljob.log-path:/tmp/voicemind-logs/xxl-job/backend}") String logPath,
            @Value("${voicemind.xxljob.log-retention-days:30}") int logRetentionDays) {
        XxlJobSpringExecutor executor = new XxlJobSpringExecutor();
        executor.setAdminAddresses(adminAddresses);
        executor.setAccessToken(accessToken);
        executor.setAppname(appname);
        if (address != null && !address.isBlank()) {
            executor.setAddress(address.trim());
        }
        if (ip != null && !ip.isBlank()) {
            executor.setIp(ip.trim());
        }
        executor.setPort(port);
        executor.setLogPath(logPath);
        executor.setLogRetentionDays(logRetentionDays);
        log.info("backend xxl-job executor configured appname={} port={} admin={}", appname, port, adminAddresses);
        return executor;
    }
}
