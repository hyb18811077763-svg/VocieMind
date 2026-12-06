package com.xiaomi.eagle.ai;

import java.util.function.Supplier;

/** 本轮同步取数的数据集范围；每次工具执行显式绑定，结束后恢复，禁止跨请求串数据。 */
public final class AiDatasetScope {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();
    private AiDatasetScope() { }
    public static String current() { return CURRENT.get(); }

    /** ① 进入授权数据集，② 执行业务查询，③ 无论成功失败都恢复原范围。 */
    public static <T> T withDataset(String datasetKey, Supplier<T> work) {
        String previous = CURRENT.get();
        String effective = datasetKey == null || datasetKey.isBlank() ? previous : datasetKey;
        if (effective == null) CURRENT.remove(); else CURRENT.set(effective);
        try { return work.get(); }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
}
