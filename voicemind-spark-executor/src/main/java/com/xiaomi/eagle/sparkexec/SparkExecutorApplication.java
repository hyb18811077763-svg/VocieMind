package com.xiaomi.eagle.sparkexec;

import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * VoiceMind V2.1 独立 Spark 治理执行器微服务（端口 8086，XXL-JOB 端口 9993）：
 * 物理隔离宿主机受控治理脚本调用权限，绝不向 Gateway 或 Report 暴露任何容器控制能力。
 */
@Slf4j
@SpringBootApplication
public class SparkExecutorApplication {

    public static void main(String[] args) {
        SpringApplication.run(SparkExecutorApplication.class, args);
    }

    @Bean
    @ConditionalOnProperty(prefix = "voicemind.xxljob", name = "enabled", havingValue = "true")
    public XxlJobSpringExecutor sparkXxlJobExecutor(
            @Value("${voicemind.xxljob.admin-addresses:http://127.0.0.1:18088/xxl-job-admin}") String adminAddresses,
            @Value("${voicemind.xxljob.access-token:voicemind-xxl-token-20261206}") String accessToken,
            @Value("${voicemind.xxljob.appname:voicemind-spark-executor}") String appname,
            @Value("${voicemind.xxljob.address:http://host.docker.internal:9993/}") String address,
            @Value("${voicemind.xxljob.ip:}") String ip,
            @Value("${voicemind.xxljob.port:9993}") int port,
            @Value("${voicemind.xxljob.log-path:/tmp/voicemind-logs/xxl-job/spark}") String logPath,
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
        log.info("spark xxl-job executor configured appname={} port={} admin={}", appname, port, adminAddresses);
        return executor;
    }
}
