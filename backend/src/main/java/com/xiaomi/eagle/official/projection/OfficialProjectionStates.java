package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.official.OfficialSyncStates;

/**
 * 投影层（5B）的状态常量与"义务是否已保留"的唯一判定。
 *
 * <p>为什么再开一个常量类而不改 {@link OfficialSyncStates}：5A 的常量是接收侧契约，
 * 本轮只允许新增文件；这里<b>复用同一批字符串值</b>（不是另造一套），额外补投影层
 * 才有的 {@link #QUARANTINED}，保证 Mongo 里 5A 写下的 PENDING 文档能被本轮扫描到。
 *
 * <pre>
 *   PENDING|FAILED(retryable) --CAS+租约--> PROJ_CLAIMED --写成功--> PROJECTED
 *   PROJ_CLAIMED --可重试异常--> PENDING(退避) / FAILED(次数用尽)
 *   PROJ_CLAIMED --不可重试(400 mapping)--> FAILED(retryable=false)
 *   PROJ_CLAIMED --409 但同版异内容--> QUARANTINED（人工确认，不再自动重投）
 * </pre>
 */
public final class OfficialProjectionStates {

    public static final String PENDING = OfficialSyncStates.PENDING;
    public static final String CLAIMED = OfficialSyncStates.CLAIMED;
    public static final String PROJECTED = OfficialSyncStates.PROJECTED;
    public static final String FAILED = OfficialSyncStates.FAILED;
    /** 409 核实后内容不一致：可能是另一个写入者占了同一 _id，绝不能自动覆盖。 */
    public static final String QUARANTINED = "PROJ_QUARANTINED";

    private OfficialProjectionStates() {
    }

    public static boolean isProjected(String state) {
        return PROJECTED.equals(state);
    }

    /** 终态或"已安排重试/已隔离"都算义务已保留（Mongo 里有据可查、可被对账捞出）。 */
    public static boolean obligationKept(String state) {
        return PROJECTED.equals(state) || PENDING.equals(state) || FAILED.equals(state)
                || QUARANTINED.equals(state) || CLAIMED.equals(state);
    }
}
