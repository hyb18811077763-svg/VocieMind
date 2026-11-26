package com.xiaomi.eagle.collect.contract;

import com.xiaomi.eagle.collect.source.CollectSourceResolver;
import com.xiaomi.eagle.collect.source.CollectTargetGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;

/**
 * 受控目标解析：把「来源名 + 目标 URL」收敛成员工可以访问的地址。
 *
 * <p>两道闸门：来源必须在受控登记里（数据库来源或配置来源，解析顺序与页面、规划器同一份），
 * 目标必须通过 {@link CollectTargetGuard} 的协议/主机/端口校验，并且以该来源的允许前缀开头。
 * 员工侧执行前会再解析一次，避免消息被改写后绕过校验直接打内网。
 *
 * <p>为什么这里要改成查数据库：来源改成页面维护后，员工侧还只认配置文件，
 * 就会出现「手动提交成功、执行时报来源未登记」——批次已建、任务必败，比根本提交不了更难查。
 */
@Component
@RequiredArgsConstructor
public class CollectTargetResolver {

    private final CollectSourceResolver sourceResolver;
    private final CollectTargetGuard guard;

    /** 解析结果：来源标识、来源类型、规范化后的 URL。 */
    public record ResolvedTarget(String sourceName, String sourceType, String url) {
    }

    public ResolvedTarget resolve(String sourceName, String targetUrl) {
        if (sourceName == null || sourceName.isBlank()) {
            throw new IllegalArgumentException("来源不能为空");
        }
        CollectSourceResolver.ResolvedSource source = sourceResolver.byCode(sourceName);
        if (source == null) {
            throw new IllegalArgumentException("来源未在受控配置或采集来源表中登记: " + sourceName);
        }
        if (targetUrl == null || targetUrl.isBlank()) {
            throw new IllegalArgumentException("目标地址不能为空");
        }
        URI uri = guard.validate(targetUrl);
        if (source.baseUrl() != null && !source.baseUrl().isBlank()
                && !uri.toString().startsWith(source.baseUrl())) {
            throw new IllegalArgumentException("目标超出受控来源 " + sourceName + " 的允许范围");
        }
        return new ResolvedTarget(sourceName, source.type(), uri.toString());
    }
}
