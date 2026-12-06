package com.xiaomi.eagle.ai.prompt;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.config.NacosAiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 配置快照的唯一持有者：读取 current()、原子应用远端内容、记录状态。
 *
 * <p>关键点：
 * <ul>
 *   <li>快照不可变，用 AtomicReference 一次 set；请求拿到引用后不会看到「半更新」。</li>
 *   <li>两份文档独立应用，但每次都基于「当前有效的另一份」重建完整快照。</li>
 *   <li>内容哈希相同则幂等：不换版本、不重复记 appliedAt。</li>
 *   <li>失败只更新 lastRejected 元信息，current 保持不变（包括首次从未成功时保持本地）。</li>
 *   <li>本类不原地修改 AiProperties，也不让调用方在请求中间回读。</li>
 * </ul>
 */
@Slf4j
@Component
public class AiConfigManager implements AiConfigProvider {

    public static final String LOCAL_PROMPTS_RESOURCE = "ai/config/default-prompts.yaml";
    private static final String CONNECTION_UNKNOWN = "UNKNOWN";
    private static final String CONNECTION_UP = "UP";
    private static final String CONNECTION_DOWN = "DOWN";

    private final AiProperties properties;
    private final NacosAiProperties nacos;
    private final AiPromptBundle localPrompts;
    private final AtomicReference<AiConfigSnapshot> current;
    private volatile String connectionStatus = CONNECTION_UNKNOWN;
    private volatile String connectionReason;
    private volatile Instant lastAppliedAt;
    private volatile Instant lastRejectedAt;
    private volatile String lastRejectedReason;

    @Autowired
    public AiConfigManager(AiProperties properties, NacosAiProperties nacos) {
        this(properties, nacos, loadLocalPrompts());
    }

    /** 测试入口：直接给本地提示词包，避免依赖 classpath 之外的 Spring 上下文。 */
    public AiConfigManager(AiProperties properties, NacosAiProperties nacos, AiPromptBundle localPrompts) {
        this.properties = properties;
        this.nacos = nacos;
        this.localPrompts = localPrompts;
        this.current = new AtomicReference<>(localSnapshot());
    }

    @Override
    public AiConfigSnapshot current() {
        return current.get();
    }

    /** 状态查询：只读内存，不请求 Nacos、不调用模型、不含提示词正文与凭证。 */
    public Map<String, Object> status() {
        AiConfigSnapshot snapshot = current.get();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", nacos != null && nacos.isEnabled());
        map.put("group", nacos == null ? null : nacos.getGroup());
        map.put("promptsDataId", nacos == null ? null : nacos.getPromptsDataId());
        map.put("runtimeDataId", nacos == null ? null : nacos.getRuntimeDataId());
        map.put("effectiveConfigVersion", snapshot.effectiveConfigVersion());
        map.put("promptDeclaredVersion", snapshot.promptDeclaredVersion());
        map.put("runtimeDeclaredVersion", snapshot.runtimeDeclaredVersion());
        map.put("promptContentHash", snapshot.promptContentHash());
        map.put("runtimeContentHash", snapshot.runtimeContentHash());
        map.put("promptsSource", snapshot.promptsSource());
        map.put("runtimeSource", snapshot.runtimeSource());
        map.put("connectionStatus", connectionStatus);
        map.put("connectionReason", connectionReason);
        map.put("lastAppliedAt", lastAppliedAt == null ? null : lastAppliedAt.toString());
        map.put("lastRejectedAt", lastRejectedAt == null ? null : lastRejectedAt.toString());
        map.put("lastRejectedReason", lastRejectedReason);
        return map;
    }

    /**
     * 应用一份提示词文档。返回结果只说明「是否切换」，失败原因用受控错误码。
     */
    public synchronized ApplyResult applyPrompts(String yaml) {
        AiPromptBundle bundle;
        try {
            bundle = AiConfigParser.parsePrompts(yaml);
        } catch (AiConfigException e) {
            return reject(e.reasonCode());
        }
        AiConfigSnapshot old = current.get();
        String hash = AiConfigParser.promptHash(bundle);
        if (Objects.equals(hash, old.promptContentHash())
                && AiConfigSnapshot.SOURCE_NACOS.equals(old.promptsSource())) {
            // 相同内容重复推送：幂等，不换版本也不刷新 appliedAt
            return new ApplyResult(false, "IDEMPOTENT", old);
        }
        return publish(old, bundle, old.runtimeSettings(), hash, old.runtimeContentHash(),
                AiConfigSnapshot.SOURCE_NACOS, old.runtimeSource());
    }

    /** 应用一份运行参数文档；提示词保持当前有效那份。 */
    public synchronized ApplyResult applyRuntime(String yaml) {
        AiRuntimeSettings settings;
        try {
            settings = AiConfigParser.parseRuntime(yaml);
        } catch (AiConfigException e) {
            return reject(e.reasonCode());
        }
        AiConfigSnapshot old = current.get();
        String hash = AiConfigParser.runtimeHash(settings);
        if (Objects.equals(hash, old.runtimeContentHash())
                && AiConfigSnapshot.SOURCE_NACOS.equals(old.runtimeSource())) {
            return new ApplyResult(false, "IDEMPOTENT", old);
        }
        return publish(old, old.promptBundle(), settings, old.promptContentHash(), hash,
                old.promptsSource(), AiConfigSnapshot.SOURCE_NACOS);
    }

    /** 连接状态只由实际 SDK 调用结果驱动；本地模式永远 UNKNOWN。 */
    public void markConnectionUp() {
        this.connectionStatus = CONNECTION_UP;
        this.connectionReason = null;
    }

    /** 启用但连接参数不完整：客户端不创建，状态显示 LOCAL_BOOTSTRAP_INVALID。 */
    public void markBootstrapInvalid(String reasonCode) {
        this.connectionStatus = "LOCAL_BOOTSTRAP_INVALID";
        this.connectionReason = reasonCode;
    }

    public void markConnectionDown(String reasonCode) {
        this.connectionStatus = CONNECTION_DOWN;
        this.connectionReason = reasonCode;
    }

    private ApplyResult publish(AiConfigSnapshot old, AiPromptBundle prompts, AiRuntimeSettings runtime,
                                String promptHash, String runtimeHash, String promptsSource,
                                String runtimeSource) {
        String effective = AiCanonicalJson.effectiveVersion(promptHash, runtimeHash);
        AiConfigSnapshot next = new AiConfigSnapshot(prompts, runtime, promptHash, runtimeHash,
                effective, promptsSource, runtimeSource, Instant.now());
        current.set(next);
        lastAppliedAt = next.appliedAt();
        log.info("ai.config applied version={} promptHash={} runtimeHash={}",
                effective, shortHash(promptHash), shortHash(runtimeHash));
        return new ApplyResult(true, null, next);
    }

    private ApplyResult reject(String reasonCode) {
        lastRejectedAt = Instant.now();
        lastRejectedReason = reasonCode;
        log.warn("ai.config rejected reason={}", reasonCode);
        return new ApplyResult(false, reasonCode, current.get());
    }

    private AiConfigSnapshot localSnapshot() {
        AiRuntimeSettings runtime = AiConfigParser.localRuntime(
                properties.getProvider(), properties.isAgentEnabled(), properties.getModel(),
                properties.getTemperature(), properties.getMaxOutputTokens(),
                properties.getModelBudgetMs(), properties.getRequestTimeoutMs(),
                properties.getMaxToolCalls(), properties.getMaxModelCalls(),
                properties.getHistoryTurns(), properties.getHistoryChars());
        String promptHash = AiConfigParser.promptHash(localPrompts);
        String runtimeHash = AiConfigParser.runtimeHash(runtime);
        return new AiConfigSnapshot(localPrompts, runtime, promptHash, runtimeHash,
                AiCanonicalJson.effectiveVersion(promptHash, runtimeHash),
                AiConfigSnapshot.SOURCE_LOCAL, AiConfigSnapshot.SOURCE_LOCAL, Instant.now());
    }

    /**
     * 本地默认提示词从 classpath 读取：和远端同一套校验，避免「本地能跑、远端被拒」的差异。
     * 读不到或校验失败属于打包错误，直接启动失败比静默空提示词安全。
     */
    public static AiPromptBundle loadLocalPrompts() {
        try (InputStream in = new ClassPathResource(LOCAL_PROMPTS_RESOURCE).getInputStream()) {
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return AiConfigParser.parsePrompts(yaml);
        } catch (Exception e) {
            throw new IllegalStateException("本地默认提示词缺失或非法：" + LOCAL_PROMPTS_RESOURCE, e);
        }
    }

    private String shortHash(String hash) {
        return hash == null ? null : hash.substring(0, 8);
    }

    /**
     * 应用结果。
     *
     * @param applied 是否真的切换了版本
     * @param reason  未切换原因：IDEMPOTENT 或受控错误码
     */
    public record ApplyResult(boolean applied, String reason, AiConfigSnapshot snapshot) {
    }
}
