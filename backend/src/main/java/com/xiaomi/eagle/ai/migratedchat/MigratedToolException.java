package com.xiaomi.eagle.ai.migratedchat;

/** 工具门禁拒绝：reasonCode 直接进审计与过程事件，前端与日志都不看异常文案。 */
public class MigratedToolException extends RuntimeException {

    private final String reasonCode;

    public MigratedToolException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
