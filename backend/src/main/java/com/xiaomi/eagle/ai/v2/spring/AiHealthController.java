package com.xiaomi.eagle.ai.v2.spring;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class AiHealthController {

    @GetMapping("/api/ai/health")
    public Map<String, Object> health() {
        return Map.of("service", "voicemind-ai", "status", "UP");
    }
}
