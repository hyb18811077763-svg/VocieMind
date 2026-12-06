package com.xiaomi.eagle.collect.contract;

/**
 * 采集与结果异步投递传输端口（支持 RocketMQ / RabbitMQ / Shadow 双写切换）。
 */
public interface CollectTransportPort {

    boolean available();

    void send(String topic, String key, String body) throws Exception;

    String transportName();
}
