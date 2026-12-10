package com.xiaomi.eagle.ai.v2;

import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 每个进程启动生成一次的 worker 身份，不能复用旧进程 ID。
 * 领取/续租/终态都以它和 attempts 代次做条件，滚动重启时新进程不会误接管有效租约。
 */
@Component
public class AiWorkerIdentity {

    private final String id = "wk-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

    public String id() {
        return id;
    }
}
