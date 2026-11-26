package com.xiaomi.eagle.official;

import java.util.Optional;

/**
 * 正式结果的持久化原语（只做"读 / 插入 / 条件替换"，不含任何业务判断）。
 *
 * <p>把 CAS 语义拆成原语有两个目的：
 * <ul>
 *   <li>Mongo 实现只管 {@code _id} + {@code nlp.resultVersion} 的条件，不掺"该不该写"的策略；</li>
 *   <li>单测可以用内存假实现替换，策略（STALE / IDEMPOTENT / CONFLICT）走的是生产代码。</li>
 * </ul>
 */
public interface OfficialDocStore {

    Optional<OfficialNlpDoc> load(String officialKey);

    /** 插入新文档；{@code _id} 已存在返回 false（并发同版本由上层重读判定）。 */
    boolean insert(OfficialNlpDoc doc);

    /**
     * 仅当已存 {@code nlp.resultVersion} 小于 {@code versionThreshold} 时整体替换。
     * 返回 false 表示条件不满足（已被更高版本写入），上层必须重读再判，不能当成功。
     */
    boolean replaceIfOlderThan(OfficialNlpDoc doc, int versionThreshold);

    /** 幂等建索引（Mongo 实现会真正建，内存实现在单测里是空操作）。 */
    default void ensureIndexes() {
    }
}
