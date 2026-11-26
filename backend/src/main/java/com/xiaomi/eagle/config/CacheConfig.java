package com.xiaomi.eagle.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

/**
 * 本地缓存（进程内）配置。
 *
 * <p>对应原架构中「本地缓存加速关联查询与计算结果」的口径 —— 它不是集中式缓存 Redis。
 */
@Configuration
public class CacheConfig {

    public static final String DASHBOARD = "dashboard";
    public static final String STATISTICS = "statistics";

    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager manager = new CaffeineCacheManager(DASHBOARD, STATISTICS);
        manager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(1000)
                .expireAfterWrite(60, TimeUnit.SECONDS)
                .recordStats());
        return manager;
    }
}
