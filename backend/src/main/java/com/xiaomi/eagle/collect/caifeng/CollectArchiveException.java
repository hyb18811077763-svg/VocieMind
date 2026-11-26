package com.xiaomi.eagle.collect.caifeng;

/**
 * 归档失败。
 *
 * <p>{@code permanent} 区分两种情况：
 * <ul>
 *   <li>不可重试（归档键冲突、分片定义不一致）——重投一万次也是同样的结论，
 *       直接把任务收敛为失败并留痕；</li>
 *   <li>可重试（Hive 不可用、条数对不上）——退回台账等下次重放。</li>
 * </ul>
 */
public class CollectArchiveException extends RuntimeException {

    private final String code;
    private final boolean permanent;

    public CollectArchiveException(String code, String message, boolean permanent) {
        super(message);
        this.code = code;
        this.permanent = permanent;
    }

    public String code() {
        return code;
    }

    public boolean permanent() {
        return permanent;
    }

    public static CollectArchiveException permanent(String code, String message) {
        return new CollectArchiveException(code, message, true);
    }

    public static CollectArchiveException retryable(String code, String message) {
        return new CollectArchiveException(code, message, false);
    }
}
