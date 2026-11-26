package com.xiaomi.eagle.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 配置：跨域 + 前端静态资源。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final com.xiaomi.eagle.search.es.ReviewReadScopeInterceptor reviewReadScopeInterceptor;

    public WebConfig(com.xiaomi.eagle.search.es.ReviewReadScopeInterceptor reviewReadScopeInterceptor) {
        this.reviewReadScopeInterceptor = reviewReadScopeInterceptor;
    }

    /** 前端构建产物目录（相对 jar 运行目录） */
    @Value("${eagle.frontend.dist-path:../frontend/dist}")
    private String frontendDist;

    /**
     * 允许的前端来源：默认只放行本机 Vite 与 8080。
     * 加了匿名会话 cookie 之后不能再用 "*" + allowCredentials，否则任意站点可读会话。
     */
    @Value("${eagle.web.allowed-origins:http://localhost:5173,http://127.0.0.1:5173,http://localhost:8080,http://127.0.0.1:8080}")
    private String allowedOrigins;

    /** 按路径标注读取来源：search/statistics/ai/warning/report 各自的 ES 开关据此生效。 */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(reviewReadScopeInterceptor).addPathPatterns("/api/**");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns(allowedOrigins.split(","))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    /**
     * 前端构建产物会被 Maven 复制进 classpath:/static（打包时自动完成），
     * 这里额外挂上磁盘目录，便于开发期不重新打包就刷新前端。
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/static/", "file:" + frontendDist + "/");
    }
}
