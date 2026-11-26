package com.xiaomi.eagle.official.projection;

/**
 * MQ 发送端口。
 *
 * <p>抽成接口的唯一目的：发送/回执的时序（先 CAS 认领、再发、最后写回执）必须能在
 * 离线单测里断言，而不需要真的起 broker。
 */
public interface OfficialNotifyPort {

    boolean available();

    /** 发送成功返回 broker msgId；失败抛异常，由调用方保留"待补投"状态。 */
    String send(String key, String body) throws Exception;
}
