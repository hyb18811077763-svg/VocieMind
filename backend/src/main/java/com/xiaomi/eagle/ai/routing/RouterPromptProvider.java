package com.xiaomi.eagle.ai.routing;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 路由提示词来源：类路径下固定的 {@code ai/routing/router-v1.txt}，启动加载一次。
 *
 * <p>为什么不复用 {@code AiPromptComposer.composeAgent}：那段提示词要求「必须调工具」「每句证据占位符」，
 * 与无工具路由直接冲突；也不能塞进 Nacos 的 agent.role，否则一次改动同时影响两个职责不同的 Agent。
 *
 * <p>本期路由提示词不可热更新：版本与 SHA-256 随请求记录，便于回答问题时追溯到底是哪份提示词。
 * 未来若要热更新，应单独做带 schema 版本的新文档，而不是给现有两文档加字段把老配置判成非法。
 */
@Component
public class RouterPromptProvider {

    /** 固定版本号：提示词内容改动必须同时升版本，旧评测结论不得复用。 */
    public static final String ROUTER_VERSION = "router-v1";
    public static final String RESOURCE = "ai/routing/router-v1.txt";

    private final String prompt;
    private final String hash;

    public RouterPromptProvider() {
        this.prompt = load();
        this.hash = sha256(prompt);
    }

    public String prompt() {
        return prompt;
    }

    public String version() {
        return ROUTER_VERSION;
    }

    /** 完整提示词指纹（十六进制小写），只进日志/记录，不进前端。 */
    public String promptHash() {
        return hash;
    }

    private String load() {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 缺资源说明打包不完整，宁可启动失败也不要静默用空白提示词去打模型。
            throw new IllegalStateException("缺少路由提示词资源 " + RESOURCE, e);
        }
    }

    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256", e);
        }
    }
}
