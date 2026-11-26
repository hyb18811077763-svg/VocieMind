package com.xiaomi.eagle.search.es;

import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ES 客户端：只在 {@code eagle.search.es.enabled=true} 时创建。
 *
 * <p>用低阶 REST 客户端而不是 Spring Data ES：MVP 只依赖少量接口（bulk/search/alias），
 * 低阶客户端对 ES 7.x/8.x 都可用，升级不用改代码。
 */
@Configuration
@ConditionalOnProperty(name = "eagle.search.es.enabled", havingValue = "true")
public class EsClientConfig {

    @Bean(destroyMethod = "close")
    public RestClient reviewSearchRestClient(EsProperties properties) {
        HttpHost[] hosts = properties.uriList().stream()
                .map(HttpHost::create)
                .toArray(HttpHost[]::new);
        RestClientBuilder builder = RestClient.builder(hosts)
                .setRequestConfigCallback(config -> config
                        .setConnectTimeout(properties.getConnectTimeoutMs())
                        .setSocketTimeout(properties.getSocketTimeoutMs()));
        if (properties.getUsername() != null && !properties.getUsername().isBlank()) {
            BasicCredentialsProvider credentials = new BasicCredentialsProvider();
            credentials.setCredentials(AuthScope.ANY,
                    new UsernamePasswordCredentials(properties.getUsername(), properties.getPassword()));
            builder.setHttpClientConfigCallback(client -> client.setDefaultCredentialsProvider(credentials));
        }
        return builder.build();
    }
}
