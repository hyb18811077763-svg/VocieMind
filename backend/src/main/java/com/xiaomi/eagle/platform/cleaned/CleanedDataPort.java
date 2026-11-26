package com.xiaomi.eagle.platform.cleaned;

/**
 * 清洗后结果库端口。当前最小实现只做连通性与数量探测，
 * 看板统计仍走现有 H2 服务，后续换 TiDB 时只替换本接口的实现。
 */
public interface CleanedDataPort {

    CleanedDbStatus status();
}
