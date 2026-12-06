package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.prompt.AiConfigProvider;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 请求级配置快照：提交时就固定，执行中哪怕 Nacos 推送新版本也不混用。
 *
 * <p>快照按 effectiveConfigVersion 缓存，执行器重启后按记录里固定的版本回查；
 * 版本已不可得（例如进程重启且本地缓存丢失）时退回当前快照并在事件里标注，
 * 而不是悄悄换成新提示词。
 */
public class AiConfigPinner {

    private final AiConfigProvider provider;
    private final AiConfigSnapshot fallback;
    private final Map<String, AiConfigSnapshot> pinned = new ConcurrentHashMap<>();

    public AiConfigPinner(AiConfigProvider provider, AiConfigSnapshot fallback) {
        this.provider = provider;
        this.fallback = fallback;
        remember(fallback);
    }

    /** 提交时取当前快照；provider 不可用时用本地默认快照（degraded=true）。 */
    public Pinned pin() {
        try {
            AiConfigSnapshot current = provider == null ? null : provider.current();
            if (current != null) {
                remember(current);
                return new Pinned(current.effectiveConfigVersion(), current, false);
            }
        } catch (RuntimeException ignored) {
            // 配置中心不可用：继续用本地默认快照，请求不能被配置故障拖死。
        }
        return new Pinned(versionOf(fallback), fallback, true);
    }

    /** 执行时按固定版本回查；找不到时返回 fallback，绝不回读「当前最新」。 */
    public AiConfigSnapshot resolve(String version) {
        if (version == null) {
            return fallback;
        }
        AiConfigSnapshot snapshot = pinned.get(version);
        return snapshot == null ? fallback : snapshot;
    }

    public AiConfigSnapshot fallback() {
        return fallback;
    }

    private void remember(AiConfigSnapshot snapshot) {
        if (snapshot != null && snapshot.effectiveConfigVersion() != null) {
            pinned.putIfAbsent(snapshot.effectiveConfigVersion(), snapshot);
        }
    }

    public static String versionOf(AiConfigSnapshot snapshot) {
        return snapshot == null ? "local-default" : snapshot.effectiveConfigVersion();
    }

    public record Pinned(String version, AiConfigSnapshot snapshot, boolean degraded) {
    }
}
