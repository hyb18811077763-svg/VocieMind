package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.BusinessException;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 报告读取鉴权（列表 / 正文 / 预览 / 下载 / 文件补偿）。
 *
 * <p>这里同时管三件事，缺一件都等于没管：
 * <ol>
 *   <li><b>身份</b>：只认服务端能核实的来源。优先级是 {@code X-Admin-Token}（管理员口令，
 *       且必须是显式配置的非默认值）→ 网关注入的 {@code X-Authenticated-User}
 *       （{@code eagle.report.access.trust-gateway-header=true} 才采纳）→ {@code X-User}
 *       （自报身份，必须在 {@code eagle.report.access.users} 白名单内）。都没有 → 401。</li>
 *   <li><b>角色</b>：文件补偿这类写操作还要 {@code eagle.report.access.maintainers}
 *       里的维护者角色，且留下审计（操作者 / 目标版本 / 理由 / 时间）。</li>
 *   <li><b>对象级范围</b>：身份通过只说明「你是谁」，还要说明「这份报告归不归你」。
 *       先按 {@code eagle.report.access.grants}（用户 → 数据集 + SKU 集合）判定，
 *       没有该用户的 grant 时才回退到旧的 {@code allowed-scope-keys}（仅数据集维度）。
 *       不在范围内返回 403，版本 / 记录不存在也返回 403（不返回 404，避免用状态码探出别人的报告）。</li>
 * </ol>
 *
 * <p><b>网关头为什么默认不信任</b>：浏览器可以自带 {@code X-Authenticated-User}，
 * 服务端在应用层<b>无法区分</b>「网关写的」与「客户端写的」同名头（Servlet 容器只给最终值，
 * 拿不到写入方）。所以：
 * <ul>
 *   <li>{@code trust-gateway-header=false}（默认）：该头与 {@code X-User} 同等对待，必须落在白名单；</li>
 *   <li>{@code trust-gateway-header=true}：<b>只</b>认该头，{@code X-User} 完全忽略（视为网关已剥离），
 *       并可用 {@code require-gateway-proxy=true} 要求请求带 {@code X-Forwarded-*} 证据，
 *       直连入口（没有代理痕迹）直接 403；</li>
 *   <li>因此开启的前提是<b>网关先剥掉客户端自带的同名头并覆盖 {@code X-Forwarded-*}</b>。
 *       做不到这一点就不要开 —— 否则等于把「谁填个名字就能看任何报告」还回来。</li>
 * </ul>
 *
 * <p>默认值一律 fail-closed：{@code require-auth=true}，{@code users} / {@code grants} /
 * {@code allowed-scope-keys} / {@code maintainers} 全为空。空白名单 = 拒绝所有自报身份，
 * 而不是「谁都放行」（旧实现把空 {@code users} 当成 {@code *}）。
 *
 * <p>没有同源会话 Cookie 这一层：本项目后端没有任何会话组件（无 {@code HttpSession} /
 * {@code JSESSIONID}），凭空加一个只会变成「谁都能伪造的 Cookie」。浏览器场景改用
 * 「同源 fetch 带身份头取字节 → Blob URL」，身份不再进 URL。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportAccessGuard {

    /** 网关注入的可信身份头；只在 trust-gateway-header=true 时被采纳。 */
    public static final String HEADER_GATEWAY_USER = "X-Authenticated-User";

    /** 自报身份头：必须在白名单内，否则 403；网关可信模式下被忽略。 */
    public static final String HEADER_USER = "X-User";

    /** 管理员口令头（write / cross-scope）。 */
    public static final String HEADER_ADMIN_TOKEN = "X-Admin-Token";

    /** 操作者头：写操作审计用（ASCII，前端 URL 编码）。 */
    public static final String HEADER_OPERATOR = "X-Operator";

    /** 代理痕迹头：require-gateway-proxy=true 时必须至少出现一个，否则视为直连。 */
    public static final List<String> HEADER_PROXY = List.of(
            "X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Host");

    /** 演示口令的内置默认值：仅当 eagle.demo.enabled=true 时才被采纳。 */
    public static final String DEMO_ADMIN_TOKEN = "eagle-demo-admin";

    private final ReportVersionRepository versionRepository;
    private final ReportRecordRepository recordRepository;

    @Value("${eagle.report.access.require-auth:true}")
    private boolean requireAuth = true;

    /** 允许读取报告的自报身份（X-User），逗号分隔；空 = 拒绝所有自报身份。不再支持 {@code *}。 */
    @Value("${eagle.report.access.users:}")
    private String allowedUsers = "";

    /**
     * 用户 → 数据集 + SKU 集合（只读配置），形如
     * {@code alice=ds:美妆:official|sku:7002,9601;bob=ds:美妆:official|sku:2001}。
     *
     * <p>语法：{@code 用户=数据集[|sku:逗号列表][|ds:另一个数据集...]}，多用户用 {@code ;} 分隔。
     * 数据集段不带 {@code |sku:} 或写 {@code sku:*} 表示整个数据集（全盘 + 所有单品）。
     * 配了 grant 的用户以 grant 为权威判定，<b>不再</b>回退到 {@code allowed-scope-keys}。
     */
    @Value("${eagle.report.access.grants:}")
    private String grantsConfig = "";

    /**
     * 调用者被授权的数据集键（{@code ds:<名称>:<user|demo|official>}），逗号分隔。
     * 仅在用户没有 grant 条目时作为回退；空 = 只放行管理员。
     */
    @Value("${eagle.report.access.allowed-scope-keys:}")
    private String allowedScopeKeys = "";

    /** 报告文件维护者（可执行 POST /file/retry），逗号分隔；空 = 维护者通道关闭（fail-closed）。 */
    @Value("${eagle.report.access.maintainers:}")
    private String maintainers = "";

    /** 是否信任网关注入的 {@code X-Authenticated-User}；默认 false，避免任何人伪造该头绕过白名单。 */
    @Value("${eagle.report.access.trust-gateway-header:false}")
    private boolean trustGatewayHeader;

    /** true=要求请求带 {@code X-Forwarded-*} 代理痕迹，直连入口直接 403（防绕过网关）。 */
    @Value("${eagle.report.access.require-gateway-proxy:false}")
    private boolean requireGatewayProxy;

    @Value("${eagle.demo.enabled:false}")
    private boolean demoEnabled;

    @Value("${eagle.demo.admin-token:}")
    private String configuredAdminToken = "";

    @Value("${eagle.security.gateway-secret:}")
    private String gatewaySecret = "";

    private volatile String grantsParsedFrom;
    private volatile Map<String, List<Grant>> grantsCache = Map.of();

    /**
     * 调用者身份。
     *
     * @param name      身份名（日志与审计用）
     * @param admin     管理员口令通过：可跨范围（运维排查 / 客服代查）
     * @param anonymous 显式关闭鉴权（require-auth=false）时的开放态
     * @param gateway   身份来自可信网关（免白名单，但仍受 grant / 数据集范围约束）
     */
    public record Caller(String name, boolean admin, boolean anonymous, boolean gateway) {

        public Caller(String name, boolean admin, boolean anonymous) {
            this(name, admin, anonymous, false);
        }

        public String logName() {
            return name == null || name.isBlank() ? (anonymous ? "anonymous" : "unknown") : name;
        }

        /** 授权比对键：小写去空白，避免配置里大小写不一致被当成两个人。 */
        public String key() {
            return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 一条用户授权：数据集 + SKU 集合。
     *
     * @param dataset  数据集键（{@code ds:美妆:official}）
     * @param allSkus  true=整个数据集（包含全盘与所有单品）
     * @param skus     允许的单品 SKU（小写）
     */
    public record Grant(String dataset, boolean allSkus, Set<String> skus) {

        boolean allows(String datasetKey, String sku) {
            if (datasetKey == null || datasetKey.isBlank() || !datasetKey.equalsIgnoreCase(dataset)) {
                return false;
            }
            if (allSkus) {
                return true;
            }
            if (sku == null || sku.isBlank()) {
                // 全盘报告聚合了未授权的单品，只有整个数据集的授权才覆盖它
                return false;
            }
            return skus.contains(sku.trim().toLowerCase(Locale.ROOT));
        }

        String describe() {
            return allSkus ? dataset : dataset + "|sku:" + String.join(",", skus);
        }
    }

    @PostConstruct
    void warnOnRiskyGatewayTrust() {
        if (trustGatewayHeader && !requireGatewayProxy) {
            log.warn("report access: trust-gateway-header=true 且 require-gateway-proxy=false —— "
                    + "应用层无法区分浏览器自带的 {} 与网关写入的同名头，请确认网关已剥离客户端头；"
                    + "否则请开启 eagle.report.access.require-gateway-proxy=true", HEADER_GATEWAY_USER);
        }
    }

    // ------------------------------------------------------------------ 身份

    /** 只做身份校验（列表类接口用它，之后按范围过滤结果）。不通过抛 401/403。 */
    public Caller requireRead(HttpHeaders headers, String action) {
        String adminHeader = header(headers, HEADER_ADMIN_TOKEN);
        String gatewayUser = decode(header(headers, HEADER_GATEWAY_USER));
        String selfUser = decode(header(headers, HEADER_USER));

        // 直连入口先挡掉：没有代理痕迹说明请求可能根本没经过网关
        if (requireGatewayProxy && !proxied(headers)) {
            log.warn("report access denied action={} reason=direct-connection (require-gateway-proxy=true)", action);
            throw new BusinessException(403, "拒绝直连访问：报告接口只能经由网关访问（缺少 "
                    + String.join(" / ", HEADER_PROXY) + "），拒绝" + action);
        }

        if (!requireAuth) {
            String any = !gatewayUser.isBlank() ? gatewayUser : selfUser;
            return new Caller(any.isBlank() ? "anonymous" : any, false, true);
        }
        if (isAdmin(adminHeader)) {
            String who = !gatewayUser.isBlank() ? gatewayUser : selfUser;
            return new Caller(who.isBlank() ? "admin" : who + "(admin)", true, false);
        }

        String identity;
        boolean gatewayTrusted = false;
        if (trustGatewayHeader) {
            // 只认网关头：客户端自带的 X-User 一律忽略（视为网关已剥离）
            identity = gatewayUser;
            String gwSig = header(headers, com.xiaomi.eagle.contract.auth.ServiceAuthHeaders.HEADER_GATEWAY_VERIFIED);
            String traceId = header(headers, com.xiaomi.eagle.contract.auth.ServiceAuthHeaders.HEADER_TRACE_ID);
            if (!identity.isBlank() && gatewaySecret != null && !gatewaySecret.isBlank()) {
                if (!com.xiaomi.eagle.contract.auth.HmacServiceSigner.verifyGatewayUser(
                        gatewaySecret, identity, gwSig, traceId, System.currentTimeMillis())) {
                    log.warn("report access denied invalid gateway HMAC signature user={} action={}", identity, action);
                    throw new BusinessException(403, "网关签名校验失败，拒绝" + action);
                }
            }
            gatewayTrusted = !identity.isBlank();
        } else {
            identity = !gatewayUser.isBlank() ? gatewayUser : selfUser;
        }

        if (identity.isBlank()) {
            if (adminHeader != null && !adminHeader.isBlank()) {
                // 带了管理员口令但校验不通过：这是「凭证被拒」，不是「没登录」
                log.warn("report access denied admin-token-invalid action={}", action);
                throw new BusinessException(403, "管理员口令不正确或未启用（演示口令仅在 demo 模式生效），拒绝"
                        + action);
            }
            throw new BusinessException(401, action + "需要登录：请提供 "
                    + (trustGatewayHeader ? HEADER_GATEWAY_USER + "（网关）" : HEADER_USER + "（须在白名单内）")
                    + " 或管理员的 X-Admin-Token");
        }
        if (!gatewayTrusted && !isAllowedUser(identity)) {
            log.warn("report access denied user={} action={} reason=not-in-allowlist", identity, action);
            throw new BusinessException(403, "越权访问：用户 " + identity + " 无权" + action);
        }
        if (!hasAnyScope(identity)) {
            // 名单里有这个人，但一个可读数据集都没配：说清是配置缺失，别让前端误判成别的问题
            log.warn("report access denied user={} action={} reason=no-scope-configured", identity, action);
            throw new BusinessException(403, "越权访问：尚未配置可读报告范围"
                    + "（eagle.report.access.grants 或 allowed-scope-keys），用户 " + identity + " 无权" + action);
        }
        return new Caller(identity, false, false, gatewayTrusted);
    }

    /** 身份 + 对象级范围：报告版本。报告读取端点都走这一个方法。 */
    public Caller requireVersionRead(HttpHeaders headers, Long reportVersionId, String action) {
        Caller caller = requireRead(headers, action);
        requireVersion(caller, reportVersionId, action);
        return caller;
    }

    /** 身份 + 对象级范围：报告记录（记录详情 / 版本历史）。 */
    public Caller requireRecordRead(HttpHeaders headers, Long recordId, String action) {
        Caller caller = requireRead(headers, action);
        requireRecord(caller, recordId, action);
        return caller;
    }

    /**
     * 文件补偿这类写操作：身份（管理员口令或可信网关/白名单身份）→ 维护者角色 → 对象级范围。
     *
     * <p>维护者名单为空 = 通道关闭（fail-closed），不会因为「有管理员口令」就默认放行。
     * 审计用的操作者优先取 {@code X-Operator}（管理员口令流程里由人工填写），否则取身份名。
     */
    public Caller requireVersionMaintainer(HttpHeaders headers, Long reportVersionId, String action) {
        String adminHeader = header(headers, HEADER_ADMIN_TOKEN);
        String operator = decode(header(headers, HEADER_OPERATOR));
        Caller caller;
        if (isAdmin(adminHeader)) {
            String who = !operator.isBlank() ? operator : decode(header(headers, HEADER_GATEWAY_USER));
            if (!operator.isBlank()) {
                log.info("admin action={} operator={} at={}", action, operator, LocalDateTime.now());
            }
            caller = new Caller(who.isBlank() ? "admin-token" : who, true, false);
        } else {
            caller = requireRead(headers, action);
        }
        requireMaintainer(caller, reportVersionId, action);
        requireVersion(caller, reportVersionId, action);
        return caller;
    }

    /** 维护者角色：名单为空 → 403；不在名单 → 403，并留一条拒绝审计。 */
    public void requireMaintainer(Caller caller, Long reportVersionId, String action) {
        Set<String> set = allowlist(maintainers);
        String who = caller == null ? "" : caller.logName();
        if (set.isEmpty()) {
            ReportAudit.fileRetryDenied(who, reportVersionId, "维护者名单未配置（eagle.report.access.maintainers 为空）");
            throw new BusinessException(403, "维护者通道未启用（eagle.report.access.maintainers 为空），拒绝" + action);
        }
        if (caller == null || !set.contains(caller.key())) {
            ReportAudit.fileRetryDenied(who, reportVersionId, "不是报告维护者");
            throw new BusinessException(403, "越权访问：用户 " + who + " 不是报告维护者，拒绝" + action);
        }
    }

    // ------------------------------------------------------------------ 对象级范围

    /** 对象级：该版本是否属于调用者的授权范围；不属于或不存在一律 403。 */
    public void requireVersion(Caller caller, Long reportVersionId, String action) {
        if (caller == null || caller.anonymous() || caller.admin()) {
            return;
        }
        String scopeKey = scopeKeyOfVersion(reportVersionId);
        if (scopeKey == null) {
            log.warn("report access denied caller={} version={} action={} reason=version-unknown",
                    caller.logName(), reportVersionId, action);
            throw new BusinessException(403, "越权访问：报告版本不存在或不在 " + caller.logName()
                    + " 的授权范围内");
        }
        if (!canReadScope(caller, scopeKey)) {
            log.warn("report access denied caller={} version={} scope={} action={} reason=scope",
                    caller.logName(), reportVersionId, scopeKey, action);
            throw new BusinessException(403, "越权访问：用户 " + caller.logName() + " 无权" + action
                    + "（" + denialDetail(caller, scopeKey) + "）");
        }
    }

    /** 对象级：该记录是否属于调用者的授权范围；不属于或不存在一律 403。 */
    public void requireRecord(Caller caller, Long recordId, String action) {
        if (caller == null || caller.anonymous() || caller.admin()) {
            return;
        }
        String scopeKey = scopeKeyOfRecord(recordId);
        if (scopeKey == null) {
            log.warn("report access denied caller={} record={} action={} reason=record-unknown",
                    caller.logName(), recordId, action);
            throw new BusinessException(403, "越权访问：报告记录不存在或不在 " + caller.logName()
                    + " 的授权范围内");
        }
        if (!canReadScope(caller, scopeKey)) {
            log.warn("report access denied caller={} record={} scope={} action={} reason=scope",
                    caller.logName(), recordId, scopeKey, action);
            throw new BusinessException(403, "越权访问：用户 " + caller.logName() + " 无权" + action
                    + "（" + denialDetail(caller, scopeKey) + "）");
        }
    }

    /** 配置白名单与 grants 中的全部候选用户（用于站内信接收人解析）。 */
    public List<String> configuredCandidateUsers() {
        Set<String> users = new LinkedHashSet<>(allowlist(allowedUsers));
        users.addAll(parsedGrants().keySet());
        return List.copyOf(users);
    }

    /** 判定某个普通用户是否有权阅读指定 scopeKey 的报告（用于站内信接收范围过滤）。 */
    public boolean canUserReadScope(String user, String scopeKey) {
        if (user == null || user.isBlank()) {
            return false;
        }
        return canReadScope(new Caller(user, false, false, false), scopeKey);
    }

    /** 列表过滤用：调用者能不能读这个 scopeKey 下的报告。 */
    public boolean canReadScope(Caller caller, String scopeKey) {
        if (caller == null) {
            return false;
        }
        if (caller.anonymous() || caller.admin()) {
            return true;
        }
        if (scopeKey == null || scopeKey.isBlank()) {
            return false;
        }
        String dataset = ReportScopes.datasetKeyOf(scopeKey);
        String sku = ReportScopes.skuOf(scopeKey);
        List<Grant> grants = grantsOf(caller.key());
        if (grants != null) {
            for (Grant grant : grants) {
                if (grant.allows(dataset, sku)) {
                    return true;
                }
            }
            return false;
        }
        return allowedScopeSet().contains(dataset.toLowerCase(Locale.ROOT));
    }

    /** 版本 → 所属记录的业务范围键；版本或记录不存在返回 null。 */
    public String scopeKeyOfVersion(Long reportVersionId) {
        if (reportVersionId == null) {
            return null;
        }
        ReportVersion version = versionRepository.findById(reportVersionId).orElse(null);
        if (version == null) {
            return null;
        }
        return scopeKeyOfRecord(version.getRecordId());
    }

    public String scopeKeyOfRecord(Long recordId) {
        if (recordId == null) {
            return null;
        }
        ReportRecord record = recordRepository.findById(recordId).orElse(null);
        return record == null ? null : record.getScopeKey();
    }

    /** 给前端用的具体拒绝原因：哪个数据集、哪个 SKU、你手里有什么。 */
    public String denialDetail(Caller caller, String scopeKey) {
        String dataset = ReportScopes.datasetKeyOf(scopeKey);
        String sku = ReportScopes.skuOf(scopeKey);
        String target = sku.isBlank() ? dataset + "（全盘）" : dataset + "（SKU:" + sku + "）";
        List<Grant> grants = caller == null ? null : grantsOf(caller.key());
        String mine;
        if (grants == null) {
            Set<String> legacy = allowedScopeSet();
            mine = legacy.isEmpty() ? "未配置" : String.join(",", legacy);
        } else if (grants.isEmpty()) {
            mine = "未配置";
        } else {
            List<String> parts = new ArrayList<>();
            for (Grant grant : grants) {
                parts.add(grant.describe());
            }
            mine = String.join(",", parts);
        }
        return "该报告属于 " + target + "，你的授权范围是 " + mine;
    }

    // ------------------------------------------------------------------ 授权配置

    /** 该用户是否有任何可用授权（grant 条目，或旧的全局数据集白名单）。 */
    private boolean hasAnyScope(String identity) {
        if (grantsOf(identity.toLowerCase(Locale.ROOT)) != null) {
            return true;
        }
        return !allowedScopeSet().isEmpty();
    }

    /** 用户的 grant 条目；没有该用户（或该用户 grant 写空）返回 null 表示「走旧配置」。 */
    private List<Grant> grantsOf(String userKey) {
        if (userKey == null || userKey.isBlank()) {
            return null;
        }
        return parsedGrants().get(userKey);
    }

    private Map<String, List<Grant>> parsedGrants() {
        String raw = grantsConfig == null ? "" : grantsConfig;
        Map<String, List<Grant>> cached = grantsCache;
        if (raw.equals(grantsParsedFrom) && cached != null) {
            return cached;
        }
        Map<String, List<Grant>> parsed = parseGrants(raw);
        grantsCache = parsed;
        grantsParsedFrom = raw;
        return parsed;
    }

    /**
     * 解析 {@code alice=ds:美妆:official|sku:7002,9601;bob=ds:美妆:official|sku:2001}。
     *
     * <p>非法片段只跳过并告警：配置写错时宁可少授权（fail-closed），也不要整条链路起不来。
     */
    static Map<String, List<Grant>> parseGrants(String raw) {
        Map<String, List<Grant>> out = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String entry : raw.split(";")) {
            String item = entry == null ? "" : entry.trim();
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                log.warn("report access grants: 忽略无法解析的条目（应为 用户=数据集）: {}", item);
                continue;
            }
            String user = item.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String spec = item.substring(eq + 1).trim();
            if (user.isEmpty()) {
                continue;
            }
            List<Grant> grants = new ArrayList<>();
            for (String block : splitDatasets(spec)) {
                Grant grant = parseGrant(block);
                if (grant != null) {
                    grants.add(grant);
                }
            }
            if (grants.isEmpty()) {
                log.warn("report access grants: 用户 {} 的授权为空或格式不合法，视为无授权: {}", user, spec);
                continue;
            }
            out.put(user, List.copyOf(grants));
        }
        return out;
    }

    /** {@code ds:a:official|sku:1,2|ds:b:user} → 两个数据集段。 */
    private static List<String> splitDatasets(String spec) {
        List<String> blocks = new ArrayList<>();
        if (spec == null || spec.isBlank()) {
            return blocks;
        }
        String normalized = spec.replace("|ds:", "|DS:");
        for (String block : normalized.split("\\|DS:")) {
            String part = block.trim();
            if (part.isEmpty()) {
                continue;
            }
            if (part.regionMatches(true, 0, "ds:", 0, 3)) {
                blocks.add(part);
            } else {
                blocks.add("ds:" + part);
            }
        }
        return blocks;
    }

    private static Grant parseGrant(String block) {
        if (block == null || block.isBlank()) {
            return null;
        }
        String raw = block.trim();
        String dataset = raw;
        String skuPart = null;
        int bar = raw.indexOf('|');
        if (bar >= 0) {
            dataset = raw.substring(0, bar).trim();
            skuPart = raw.substring(bar + 1).trim();
        }
        if (!ReportScopes.isDatasetKey(dataset)) {
            log.warn("report access grants: 数据集键不合法，跳过: {}", raw);
            return null;
        }
        if (skuPart == null || skuPart.isBlank()) {
            return new Grant(dataset, true, Set.of());
        }
        String tail = skuPart;
        if (tail.toLowerCase(Locale.ROOT).startsWith("sku:")) {
            tail = tail.substring(4).trim();
        }
        if ("*".equals(tail)) {
            return new Grant(dataset, true, Set.of());
        }
        Set<String> skus = new LinkedHashSet<>();
        for (String sku : tail.split(",")) {
            String value = sku.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) {
                skus.add(value);
            }
        }
        if (skus.isEmpty()) {
            return new Grant(dataset, true, Set.of());
        }
        return new Grant(dataset, false, Set.copyOf(skus));
    }

    /** 白名单匹配：空名单 = 全部拒绝；不再有 {@code *} 通配，跨范围由管理员口令承担。 */
    private boolean isAllowedUser(String user) {
        return allowlist(allowedUsers).contains(user.trim().toLowerCase(Locale.ROOT));
    }

    private Set<String> allowedScopeSet() {
        return allowlist(allowedScopeKeys);
    }

    static Set<String> allowlist(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(value -> value.toLowerCase(Locale.ROOT))
                .forEach(out::add);
        return out;
    }

    // ------------------------------------------------------------------ 口令与头

    private boolean isAdmin(String header) {
        String token = resolvedAdminToken();
        if (header == null || header.isBlank() || token.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(header.trim().getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 管理员口令的最终取值：显式配置的非空值优先；没配时只有 demo 模式才回落到
     * {@link #DEMO_ADMIN_TOKEN}，其余情况返回空串 —— 空串意味着「管理员通道关闭」，
     * 任何口令都不再被接受（fail-closed）。
     */
    private String resolvedAdminToken() {
        String configured = configuredAdminToken == null ? "" : configuredAdminToken.trim();
        if (!configured.isEmpty()) {
            return configured;
        }
        return demoEnabled ? DEMO_ADMIN_TOKEN : "";
    }

    private static boolean proxied(HttpHeaders headers) {
        if (headers == null) {
            return false;
        }
        for (String name : HEADER_PROXY) {
            String value = headers.getFirst(name);
            if (value != null && !value.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static String header(HttpHeaders headers, String name) {
        return headers == null ? null : headers.getFirst(name);
    }

    private static String decode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return URLDecoder.decode(raw.trim(), StandardCharsets.UTF_8).trim();
        } catch (IllegalArgumentException e) {
            return raw.trim();
        }
    }
}
