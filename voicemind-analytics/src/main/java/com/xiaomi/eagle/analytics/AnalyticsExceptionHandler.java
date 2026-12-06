package com.xiaomi.eagle.analytics;

import com.xiaomi.eagle.contract.auth.ScopeAuthException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class AnalyticsExceptionHandler {

    @ExceptionHandler(ScopeAuthException.class)
    public ResponseEntity<Map<String, Object>> handleScopeAuth(ScopeAuthException ex) {
        return ResponseEntity.status(ex.getHttpStatus())
                .body(Map.of(
                        "error", ex.getCode(),
                        "message", ex.getMessage() == null ? ex.getCode() : ex.getMessage(),
                        "status", ex.getHttpStatus()
                ));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest()
                .body(Map.of(
                        "error", "BAD_REQUEST",
                        "message", ex.getMessage() == null ? "invalid request" : ex.getMessage(),
                        "status", 400
                ));
    }
}
