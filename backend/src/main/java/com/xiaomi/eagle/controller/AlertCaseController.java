package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.service.AlertCaseService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/cases")
@RequiredArgsConstructor
public class AlertCaseController {

    private final AlertCaseService service;

    @GetMapping
    public Object list(@RequestParam(required = false) String type,
                       @RequestParam(required = false) String status,
                       @RequestParam(defaultValue = "1") int page,
                       @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(service.list(type, status, page, size));
    }

    @GetMapping("/{id}")
    public Object detail(@PathVariable Long id) {
        return ApiResponse.ok(service.detail(id));
    }

    public record Change(String status, String operator, String owner, String note, Long expectedVersion) {
    }

    @PostMapping("/{id}/transition")
    public Object change(@PathVariable Long id, @RequestBody Change c) {
        return ApiResponse.ok(service.update(id, c.status(), c.operator(), c.owner(), c.note(), c.expectedVersion()));
    }
}
