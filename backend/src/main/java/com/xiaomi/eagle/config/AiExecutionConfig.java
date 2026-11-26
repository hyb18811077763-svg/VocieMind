package com.xiaomi.eagle.config;

import com.xiaomi.eagle.ai.AiProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * AI 专用执行器：所有模型入口共用同一个有界池，排队也消耗预算。
 * 不用公用 ForkJoinPool，避免看板请求把 Tomcat 线程拖死。
 */
@Configuration
public class AiExecutionConfig {

    @Bean(name = "aiExecutor", destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor aiExecutor(AiProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, properties.getConcurrency()));
        executor.setMaxPoolSize(Math.max(1, properties.getConcurrency()));
        executor.setQueueCapacity(Math.max(1, properties.getQueueCapacity()));
        executor.setThreadNamePrefix("eagle-agent-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }

    /** SSE 心跳与超时清理，线程数固定 1，不参与模型执行。 */
    @Bean(name = "aiHeartbeat", destroyMethod = "shutdown")
    public ThreadPoolTaskScheduler aiHeartbeat() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("eagle-agent-heartbeat-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.initialize();
        return scheduler;
    }
}
