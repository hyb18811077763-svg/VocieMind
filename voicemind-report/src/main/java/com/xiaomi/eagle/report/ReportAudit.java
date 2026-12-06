package com.xiaomi.eagle.report;

import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.regex.Pattern;

/**
 * 报告文件补偿审计。
 *
 * <p>只记四件事：<b>操作者、目标版本、理由、时间</b>。这三条约束是硬性的：
 * <ul>
 *   <li>不记口令（{@code X-Admin-Token} 只在内存里比对，永不进日志）；</li>
 *   <li>不记签名 URL（日志一旦落到共享采集里，等于把文件对外公开）；</li>
 *   <li>理由是人填的自由文本，可能被粘进整段 curl（含 token / 签名），所以先脱敏再落日志。</li>
 * </ul>
 */
@Slf4j
public final class ReportAudit {

    /** 完整 URL：预签名地址的参数里就带签名，整段替换掉。 */
    private static final Pattern URL = Pattern.compile("\\bhttps?://\\S+", Pattern.CASE_INSENSITIVE);

    /** {@code key=value} 形式的凭证 / 签名参数。 */
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(x-oss-signature|x-oss-credential|x-oss-security-token|signature|access[_-]?key(?:[_-]?(?:id|secret))?"
                    + "|secret|token|password|passwd|ak|sk)\\s*=\\s*([^\\s&;,]*)");

    private static final int MAX_REASON = 200;

    private ReportAudit() {
    }

    /** 文件补偿（成功受理）审计。 */
    public static void fileRetry(String operator, Long reportVersionId, String reason) {
        log.info("report audit event=file-retry operator={} version={} reason={} at={}",
                safe(operator), reportVersionId, scrub(reason), LocalDateTime.now());
    }

    /** 文件补偿被拒审计（维护者缺失 / 不是维护者）。 */
    public static void fileRetryDenied(String operator, Long reportVersionId, String why) {
        log.warn("report audit event=file-retry-denied operator={} version={} reason={} at={}",
                safe(operator), reportVersionId, scrub(why), LocalDateTime.now());
    }

    /**
     * 理由脱敏：URL → {@code <url>}，凭证参数值 → {@code <redacted>}，换行压成空格，长度截断。
     *
     * <p>返回值可直接进日志；<b>不要</b>把它回写到业务字段（审计不该改写人工填写的原始理由）。
     */
    public static String scrub(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String text = raw.replace('\r', ' ').replace('\n', ' ').trim();
        text = URL.matcher(text).replaceAll("<url>");
        text = SECRET_KV.matcher(text).replaceAll(match -> match.group(1) + "=<redacted>");
        if (text.length() > MAX_REASON) {
            text = text.substring(0, MAX_REASON) + "…";
        }
        return text;
    }

    /** 身份名同样可能被填成怪东西：去掉控制字符并截断。 */
    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String text = value.replace('\r', ' ').replace('\n', ' ').trim();
        return text.length() > 64 ? text.substring(0, 64) + "…" : text;
    }
}
