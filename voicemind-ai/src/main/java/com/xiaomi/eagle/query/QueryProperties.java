package com.xiaomi.eagle.query;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L6 共享查询内核配置（{@code eagle.query.*}）。
 *
 * <p>为什么单独一套前缀：旧的 {@code eagle.search.es.read.*} 是按「谁在读」试点的开关，
 * L6 的读写入口要的是「范围/索引视图/预算」这类契约参数，混在一起会让两代语义互相污染。
 *
 * <p>索引视图：生产评论走 {@code eagle-mvp-reviews-v1}（非月度）；官方通道走月度索引
 * {@code <index-prefix>-yyyyMM}（Asia/Shanghai）+ 读别名。默认按官方沙箱前缀解析，
 * 与既有投影链路一致；切正式索引只改配置，不改代码。
 *
 * <p>标记 {@code PENDING_VERIFY} 的项是还没和业务确认过的阈值/别名组，必须留在配置里。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.query")
public class QueryProperties {

    /** 默认数据集（未传 datasetKey 时使用）；生产应改成按账号解析，不信任前端。 */
    private String datasetKey = "ds:美妆:official";

    /** 授权数据集白名单：不在名单内的查询直接 403，避免跨租户读。 */
    private List<String> allowedDatasetKeys = new ArrayList<>(
            List.of("ds:美妆:official", "ds:美妆:demo", "ds:美妆:nlp-test"));

    /** 月度物理索引前缀（sandbox 时自动追加 -sandbox）。 */
    private String indexPrefix = "eagle-mvp-reviews-official-v2";
    /** 读别名（月度索引全部挂在它下面；非月度模式下直接查它）。 */
    private String readAlias = "eagle-mvp-reviews-official";
    /** true=索引前缀落在隔离沙箱（与 official.projection.sandbox 对齐）。 */
    private boolean sandbox = true;
    /** true=按 publishTime 月份路由到 <prefix>-yyyyMM；false=直接查 readAlias（生产 v1 索引）。 */
    private boolean monthlyIndex = true;

    /** 默认窗口：最近 N 个完整自然日（不含今天）。 */
    private int defaultWindowDays = 7;
    /** 单次查询允许的最长范围（天）：超过直接拒绝，防止误拉全历史。 */
    private int maxRangeDays = 92;
    /** 默认页大小与硬上限。 */
    private int pageSize = 50;
    private int maxPageSize = 200;
    /** 深分页阈值：from+size 超过它就切 search_after + PIT。 */
    private int deepPageThreshold = 1000;
    /** PIT keep_alive。 */
    private String pitKeepAlive = "1m";
    /** 单次请求最大并发分片查询数（预留：多商品/多指标并行）。 */
    private int maxConcurrency = 4;
    /** 重试次数（只对可重试错误生效；执行层当前不重试超时，避免放大压力）。 */
    private int maxRetries = 2;
    /** 证据列表硬上限。 */
    private int maxEvidence = 500;

    /**
     * 系列 / SPU 别名组（PENDING_VERIFY）。
     *
     * <p>真实 {@code dim_product} 只有 sku/title/status，没有 spu/series 列，
     * 所以系列解析只能来自两处：{@code cfg_source_id_map} 里已确认的 SPU/SERIES 别名，
     * 以及这里人工确认的组。缺失的组一律报「不存在」，绝不按 sku 前缀猜。
     */
    private Map<String, List<String>> series = new LinkedHashMap<>();

    /** 允许被当作别名解析的 cfg_source_id_map.entity_type 取值。 */
    private List<String> aliasEntityTypes = new ArrayList<>(List.of("PRODUCT", "SKU", "ALIAS", "SPU", "SERIES"));

    public String effectiveIndexPrefix() {
        return sandbox ? indexPrefix + "-sandbox" : indexPrefix;
    }

    public String effectiveReadAlias() {
        return sandbox ? readAlias + "-sandbox" : readAlias;
    }

    public int safePageSize(Integer size) {
        int value = size == null ? pageSize : size;
        return Math.max(1, Math.min(value, Math.max(1, maxPageSize)));
    }
}
