package com.xiaomi.eagle.search.es;

/**
 * 数据集键的两代写法互转。
 *
 * <p>批次表里存的是旧名（{@code beauty-demo} / {@code user}），ES 与查询参数里存的是
 * {@code ds:<核心>:demo|user}。任何「按数据集数源表条数」的地方都要同时认两代，否则会把
 * 别的数据集导进来的评论算成自己的。
 */
public final class DatasetKeys {

    private DatasetKeys() {
    }

    /** {@code ds:美妆:user} → {@code user}；{@code ds:美妆:demo} → {@code beauty-demo}。 */
    public static String legacyOf(String datasetKey) {
        if (datasetKey == null || datasetKey.isBlank()) {
            return "";
        }
        String key = datasetKey.trim();
        int idx = key.lastIndexOf(':');
        String tail = idx >= 0 ? key.substring(idx + 1) : key;
        return "demo".equals(tail) ? "beauty-demo" : tail;
    }

    /** 本次是否是「本数据集」的评论：没有批次的种子数据归演示数据集。 */
    public static boolean sameScope(String datasetKey, String commentBatchNo, String batchDatasetKey) {
        if (commentBatchNo == null || commentBatchNo.isBlank() || batchDatasetKey == null) {
            return "demo".equals(tailOf(datasetKey));
        }
        return batchDatasetKey.equals(datasetKey) || batchDatasetKey.equals(legacyOf(datasetKey));
    }

    private static String tailOf(String datasetKey) {
        if (datasetKey == null) {
            return "";
        }
        int idx = datasetKey.lastIndexOf(':');
        return idx >= 0 ? datasetKey.substring(idx + 1) : datasetKey;
    }
}
