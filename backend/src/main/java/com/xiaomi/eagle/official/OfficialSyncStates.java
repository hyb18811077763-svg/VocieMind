package com.xiaomi.eagle.official;

/**
 * Mongo 文档内 {@code syncTask.state} 的合法取值与迁移。
 *
 * <pre>
 *   RECEIVED --(已落 Mongo，待发通知)--> PENDING
 *   PENDING|FAILED --claim(CAS+租约)--> PROJ_CLAIMED
 *   PROJ_CLAIMED --成功/409--> PROJECTED
 *   PROJ_CLAIMED --异常--> PENDING(重启退避) / FAILED(不可重试或超次数)
 *   FAILED --对账/人工--> PENDING
 * </pre>
 *
 * <p>本轮（5A 接收落库）只产生 {@link #RECEIVED} 与 {@link #PENDING}；
 * 其余常量先固定下来，供投影层/对账层直接复用，避免各层各写一套字符串。
 */
public final class OfficialSyncStates {

    public static final String RECEIVED = "RECEIVED";
    public static final String PENDING = "PENDING";
    public static final String CLAIMED = "PROJ_CLAIMED";
    public static final String PROJECTED = "PROJECTED";
    public static final String FAILED = "FAILED";

    private OfficialSyncStates() {
    }

    public static boolean isTerminal(String state) {
        return PROJECTED.equals(state);
    }
}
