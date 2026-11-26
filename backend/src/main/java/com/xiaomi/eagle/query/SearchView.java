package com.xiaomi.eagle.query;

import java.time.YearMonth;
import java.util.List;

/**
 * 搜索视图：这次查询到底打哪些索引。
 *
 * <p>月度索引是「按 publishTime 路由」的物理前提：一个月一个索引，跨月查询必须把两个
 * （或多个）物理索引拼进同一个请求，否则会漏掉边界月份的数据。
 *
 * <p>{@code missingIndices} 非空表示预期存在的月份索引缺失。这不是「0 条」，
 * 上游必须按 {@link QueryDataStatus#DATA_MISSING} 处理，不能拿 0 去算差评率。
 */
public record SearchView(String indexPrefix, String readAlias, boolean monthly,
                         List<YearMonth> months, List<String> targets, List<String> missingIndices) {

    public SearchView {
        months = months == null ? List.of() : List.copyOf(months);
        targets = targets == null ? List.of() : List.copyOf(targets);
        missingIndices = missingIndices == null ? List.of() : List.copyOf(missingIndices);
    }

    public boolean complete() {
        return missingIndices.isEmpty() && !targets.isEmpty();
    }

    /** 逗号拼接的多索引目标（ES 的 /a,b/_search）。 */
    public String targetExpression() {
        return String.join(",", targets);
    }

    public String describe() {
        return monthly ? "monthly:" + String.join(",", targets) : "alias:" + readAlias;
    }
}
