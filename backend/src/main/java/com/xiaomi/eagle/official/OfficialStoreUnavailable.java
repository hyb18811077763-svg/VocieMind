package com.xiaomi.eagle.official;

/** Mongo（正式结果真源）不可用：接收必须失败，绝不能"先收下来再说"。 */
public class OfficialStoreUnavailable extends RuntimeException {

    public OfficialStoreUnavailable(String message) {
        super(message);
    }

    public OfficialStoreUnavailable(String message, Throwable cause) {
        super(message, cause);
    }
}
