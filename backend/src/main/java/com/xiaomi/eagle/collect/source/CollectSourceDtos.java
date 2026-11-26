package com.xiaomi.eagle.collect.source;

import java.time.LocalDateTime;
import java.util.List;

/** 采集来源接口的入参与回执。字段名与页面一一对应，避免前端再翻译一层。 */
public final class CollectSourceDtos {

    private CollectSourceDtos() {
    }

    /**
     * 来源列表/详情。
     *
     * @param builtin    来自配置文件，只读；页面上不允许改
     * @param effective  当前平台解析出来的就是这个来源（同一平台只会有一个 effective）
     * @param issue      该平台不可用的原因；blank 表示可用
     * @param lastResult 最近一次试抓结果（内存态，不落库）；null 表示本次启动还没试过
     */
    public record SourceView(Long id, String code, String name, String platform, String sourceType,
                             String baseUrl, String targetTemplate, boolean enabled, boolean builtin,
                             int configVersion, String updatedBy, LocalDateTime updatedAt,
                             boolean effective, String issue, ProbeResult lastResult) {
    }

    /** 保存来源：code 只在新建时生效，修改时以库里的为准（标识变了历史批次就对不上了）。 */
    public record SaveRequest(String code, String name, String platform, String sourceType,
                              String baseUrl, String targetTemplate, Boolean enabled, String note,
                              String operator) {
    }

    /** 试抓：可以试已保存的来源（id），也可以试还没保存的表单（其余字段）。 */
    public record ProbeRequest(Long id, String code, String platform, String sourceType,
                               String baseUrl, String targetTemplate, String sku, String date) {
    }

    /** 试抓回执：不出异常也给结构化原因，页面按 ok/errorCode 分开渲染。 */
    public record ProbeResult(boolean ok, int httpStatus, long elapsedMs, String finalUrl, int pages,
                              int totalItems, List<ProbeItem> items, boolean emptyPage,
                              String errorCode, String message, LocalDateTime probedAt) {

        public static ProbeResult failure(long elapsedMs, String url, String errorCode, String message) {
            return new ProbeResult(false, 0, elapsedMs, url, 0, 0, List.of(), false, errorCode, message,
                    LocalDateTime.now());
        }
    }

    /** 试抓看到的少量评论字段；只用于核对格式，不落库。 */
    public record ProbeItem(String id, String content, String publishTime, Integer score) {
    }
}
