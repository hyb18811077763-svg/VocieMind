package com.xiaomi.eagle.collect.caifeng;

/**
 * Hive 调用超时。
 *
 * <p>单独一个类型：调用方要能把它和「写失败」区分开——超时意味着写入可能迟到，
 * 而归档键的确定性写入允许迟到的那份被下一次重放整分区覆盖。
 */
public class HiveTimeoutException extends RuntimeException {

    public HiveTimeoutException(String message) {
        super(message);
    }
}
