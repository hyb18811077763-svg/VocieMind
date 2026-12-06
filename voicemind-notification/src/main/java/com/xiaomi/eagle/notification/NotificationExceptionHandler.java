package com.xiaomi.eagle.notification;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class NotificationExceptionHandler {

    @ExceptionHandler(NotificationAccessException.class)
    public ResponseEntity<ApiResult<Void>> handleAccess(NotificationAccessException ex) {
        int code = ex.getStatus() >= 400 && ex.getStatus() < 600 ? ex.getStatus() : 403;
        return ResponseEntity.status(code).body(ApiResult.fail(code, ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResult<Void>> handleBadArg(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResult.fail(400, ex.getMessage()));
    }
}
