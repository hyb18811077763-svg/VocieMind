package com.xiaomi.eagle.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;

/**
 * 演示环境的写操作权限闸门。
 *
 * <p>评论删除、导入回滚、索引重建/重放都会改数据或索引，共享演示时必须能区分「谁在写」，
 * 而且不能被随便一个匿名请求触发（前端隐藏按钮只是界面，拦不住直接 curl）。
 *
 * <p>约定：
 * <ul>
 *   <li>口令来自 {@code eagle.demo.admin-token}（环境变量 {@code EAGLE_DEMO_ADMIN_TOKEN}）。
 *       没配就是没配 —— 演示内置值 {@code eagle-demo-admin} 只在 {@code eagle.demo.enabled=true}
 *       时生效，生产环境不配口令等于关掉管理员通道，而不是留一个公开的默认密码；</li>
 *   <li>{@code eagle.demo.write-enabled=false} 可直接停用全部写入口，用于共享环境临时收口；</li>
 *   <li>操作者来自 {@code X-Operator}，写进审计日志，与「处置内容 + 时间」一起可追溯。</li>
 * </ul>
 */
@Slf4j
@Service
public class AdminGuard {

    /** 演示内置口令：只有 demo 模式才被采纳。 */
    public static final String DEMO_TOKEN = "eagle-demo-admin";

    @Value("${eagle.demo.admin-token:}")
    private String adminToken;

    @Value("${eagle.demo.enabled:false}")
    private boolean demoEnabled;

    @Value("${eagle.demo.write-enabled:true}")
    private boolean writeEnabled;

    /** 通过返回操作者名字；不通过抛 401/403，由统一异常处理转成 HTTP 状态。 */
    public String require(String token, String operator, String action) {
        if (!writeEnabled) {
            throw new com.xiaomi.eagle.common.BusinessException(403,
                    "写入口已关闭（eagle.demo.write-enabled=false），请由管理员在受控环境执行" + action);
        }
        if (token == null || token.isBlank()) {
            throw new com.xiaomi.eagle.common.BusinessException(401,
                    action + "属于管理员操作：请提供 X-Admin-Token（基础配置页可填写保存）");
        }
        String expected = resolvedToken();
        if (expected.isBlank()) {
            throw new com.xiaomi.eagle.common.BusinessException(403,
                    "管理员通道未启用：未配置 eagle.demo.admin-token（EAGLE_DEMO_ADMIN_TOKEN），"
                            + "且未开启 eagle.demo.enabled，拒绝执行" + action);
        }
        if (!same(token.trim(), expected)) {
            throw new com.xiaomi.eagle.common.BusinessException(403, "管理员口令不正确，拒绝执行" + action);
        }
        // HTTP 头只能放 ASCII：前端把操作者 URL 编码后放 X-Operator，这里解码回中文
        String who = operator == null || operator.isBlank() ? "unknown"
                : java.net.URLDecoder.decode(operator.trim(), java.nio.charset.StandardCharsets.UTF_8);
        log.info("admin action={} operator={} at={}", action, who, LocalDateTime.now());
        return who;
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 期望口令：显式配置优先；没配时只有 demo 模式回落到内置演示口令，其余为空（= 通道关闭）。
     */
    private String resolvedToken() {
        String configured = adminToken == null ? "" : adminToken.trim();
        if (!configured.isEmpty()) {
            return configured;
        }
        return demoEnabled ? DEMO_TOKEN : "";
    }
}
