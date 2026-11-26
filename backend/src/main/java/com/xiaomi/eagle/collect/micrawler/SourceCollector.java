package com.xiaomi.eagle.collect.micrawler;

/** 下载与解析适配器；实现方自行决定用哪个框架。 */
public interface SourceCollector {

    /**
     * 采集一个受控目标。
     *
     * @param url      受控目标地址（已通过白名单校验）
     * @param maxItems 条数上限
     * @param maxPages 页数上限
     */
    CollectedResult collect(String url, int maxItems, int maxPages);
}
