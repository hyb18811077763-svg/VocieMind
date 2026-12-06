package com.xiaomi.eagle.notification;

public class NotificationAccessException extends RuntimeException {

    private final int status;

    public NotificationAccessException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }
}
