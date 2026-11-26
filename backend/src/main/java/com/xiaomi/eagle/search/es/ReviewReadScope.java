package com.xiaomi.eagle.search.es;

import java.util.function.Supplier;

/**
 * 本次读取调用的来源（搜索 / 看板 / 问答 / 日报 / 预警）。
 *
 * <p>把「谁在读」显式带到服务层，{@code eagle.search.es.read.*} 才能按业务分批切换：
 * 关掉 search 只让搜索回落关系库，看板仍走 ES；反过来也一样。
 * 没有显式来源（后台内部调用）一律按关系库处理，避免悄悄换源。
 */
public final class ReviewReadScope {

    public enum Source {
        SEARCH, STATISTICS, AI, REPORT, WARNING
    }

    private static final ThreadLocal<Source> HOLDER = new ThreadLocal<>();
    /** 本次作用域内是否真的发过一次 ES 查询：工具审计据此写「实际数据源」。 */
    private static final ThreadLocal<Boolean> ES_USED = new ThreadLocal<>();

    private ReviewReadScope() {
    }

    static void set(Source source) {
        HOLDER.set(source);
    }

    static void clear() {
        HOLDER.remove();
    }

    public static Source current() {
        return HOLDER.get();
    }

    /** 由 ES 读取端口在查询成功后标记，供审计区分「开关打开」与「这次真读了 ES」。 */
    public static void markEsUsed() {
        ES_USED.set(Boolean.TRUE);
    }

    public static boolean esUsed() {
        return Boolean.TRUE.equals(ES_USED.get());
    }

    /** 每个工具调用前重置，避免上一次的结论串到下一次。 */
    public static void resetEsUsed() {
        ES_USED.remove();
    }

    public static <T> T with(Source source, Supplier<T> body) {
        Source previous = HOLDER.get();
        HOLDER.set(source);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                HOLDER.remove();
            } else {
                HOLDER.set(previous);
            }
        }
    }

    public static void run(Source source, Runnable body) {
        with(source, () -> {
            body.run();
            return null;
        });
    }
}
