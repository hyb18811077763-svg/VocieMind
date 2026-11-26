package com.xiaomi.eagle.search.es;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ES 统一取数配置（{@code eagle.search.es.*}）。
 *
 * <p>默认全部关闭：不配 {@code enabled=true} 时，所有读链路仍走关系库，
 * 现有行为一字不变。打开后按 {@code read.*} 分批切，出问题只关对应开关或整个 enabled。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.search.es")
public class EsProperties {

    /** 总开关：关掉后同步与 ES 读取全部停用，回落到关系库。 */
    private boolean enabled = false;

    /** 集群地址，多个用逗号分隔。 */
    private String uris = "http://localhost:9200";

    /** 可选 Basic 认证，凭据从环境注入。 */
    private String username = "";
    private String password = "";

    /**
     * 旧请求（没有带 datasetKey）使用的数据集标识。
     *
     * <p>演示态固定为样例数据集；生产接入多数据集时应改成「按租户/账号解析」，
     * 而不是信任前端传值。
     */
    private String defaultDatasetKey = "ds:美妆:demo";

    /** 物理索引（版本化）与读写别名。 */
    private String index = "eagle-mvp-reviews-v1";
    private String alias = "eagle-mvp-reviews";

    /**
     * 读索引覆盖（可带通配，例如 {@code eagle-mvp-reviews-official-v2-sandbox-*}）。
     *
     * <p>为什么需要：看板/证据走的是 L6 的按月索引族，而口碑搜索读的是同步别名（v1）。
     * 两套索引不是同一份数据，抽屉跳搜索就会出现「同一个范围两个总数」。留空=沿用别名（旧行为）。
     */
    private String readIndex = "";

    /** 建连/请求超时。 */
    private int connectTimeoutMs = 3000;
    private int socketTimeoutMs = 15000;

    /** 写入后是否立即 refresh（同步任务里批量 refresh，查询前不等待）。 */
    private boolean refreshAfterWrite = false;

    /** 同步批大小与扫描间隔。 */
    private int syncBatchSize = 500;
    private long syncIntervalMs = 5000L;
    private int syncMaxAttempts = 5;
    private int syncRetryDelaySeconds = 20;

    /** 分批切换读链路：默认全关，先开 search 试点。 */
    private Read read = new Read();

    /** 索引 schema 版本，进 _meta 做归属校验。 */
    private int schemaVersion = 1;

    @Data
    public static class Read {
        /** 评论搜索 / 详情 / 导出。 */
        private boolean search = false;
        /** 看板统计（概览、趋势、排行、标签）。 */
        private boolean statistics = false;
        /** AI 问答取数。 */
        private boolean ai = false;
        /** 日报指标与就绪。 */
        private boolean report = false;
        /** 预警试算与扫描。 */
        private boolean warning = false;
    }

    public List<String> uriList() {
        List<String> list = new ArrayList<>();
        if (uris != null) {
            for (String part : uris.split(",")) {
                if (!part.isBlank()) {
                    list.add(part.trim());
                }
            }
        }
        return list;
    }

    public boolean anyReadEnabled() {
        return read != null && (read.isSearch() || read.isStatistics() || read.isAi()
                || read.isReport() || read.isWarning());
    }
}
