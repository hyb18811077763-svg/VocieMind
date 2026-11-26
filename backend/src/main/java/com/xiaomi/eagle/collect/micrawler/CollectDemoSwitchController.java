package com.xiaomi.eagle.collect.micrawler;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.security.AdminGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验证用数据源的控制面：按「商品 + 业务日」切换返回行为。
 *
 * <p>存在的理由：验收要求「23 日稳定失败、其余日期成功，之后恢复 23 日并从后台补偿」。
 * 任务上的目标地址必须保持不变（补偿沿用原范围），所以只能让源自己按日期改变行为。
 * 仅验证环境注册，生产不会开 {@code demo-source-enabled}。
 */
@RestController
@RequestMapping("/api/collect/demo-source")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = {"enabled", "demo-source-enabled"}, havingValue = "true")
public class CollectDemoSwitchController {

    /** key = 商品|日期，value = normal / broken / slow / empty。 */
    private static final Map<String, String> MODES = new ConcurrentHashMap<>();

    private final AdminGuard adminGuard;
    private final CollectV3Properties properties;

    public static String modeOf(String sku, String date) {
        if (sku == null || date == null || date.isBlank()) {
            return "normal";
        }
        String mode = MODES.get(sku + "|" + date);
        return mode == null ? "normal" : mode;
    }

    @PostMapping("/switch")
    public Map<String, String> switchMode(@RequestParam String sku,
                                          @RequestParam String date,
                                          @RequestParam String mode,
                                          @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                          @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "切换验证数据源行为");
        String key = sku + "|" + date;
        if ("reset".equalsIgnoreCase(mode)) {
            MODES.remove(key);
            return Map.of("key", key, "mode", "normal");
        }
        MODES.put(key, mode.toLowerCase());
        return Map.of("key", key, "mode", mode.toLowerCase());
    }

    @GetMapping("/switch")
    public Map<String, String> list() {
        return new LinkedHashMap<>(MODES);
    }
}
