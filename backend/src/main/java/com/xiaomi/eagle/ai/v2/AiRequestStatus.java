package com.xiaomi.eagle.ai.v2;

import java.util.Arrays;

/**
 * 请求生命周期：PENDING → RUNNING → SUCCEEDED / FAILED / CANCELLED。
 *
 * <p>为什么必须显式 PENDING：HTTP 只负责收单（立即返回 requestId），执行器异步接手；
 * 进程在两者之间重启时，PENDING 是唯一可以安全重跑的状态，RUNNING 不行。
 */
public enum AiRequestStatus {

    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED;
    }

    public boolean active() {
        return this == PENDING || this == RUNNING;
    }

    public static boolean isTerminal(String state) {
        return Arrays.stream(values()).anyMatch(s -> s.name().equals(state) && s.terminal());
    }

    public static boolean isActive(String state) {
        return Arrays.stream(values()).anyMatch(s -> s.name().equals(state) && s.active());
    }
}
