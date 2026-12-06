package com.xiaomi.eagle.report;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class ReportHealthController {

    @GetMapping("/api/reports/health")
    public Map<String, Object> health() {
        return Map.of("service", "voicemind-report", "status", "UP");
    }
}
