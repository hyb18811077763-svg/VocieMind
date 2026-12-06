package com.xiaomi.eagle.sparkexec;

import java.util.List;

/**
 * 受控治理脚本执行抽象：只允许执行固定脚本路径与白名单参数，返回退出码、超时标记与标准输出。
 */
public interface SparkScriptRunner {

    record ScriptOutcome(
            boolean timedOut,
            int exitCode,
            String parsedStatus,
            Long govVersion,
            Long partitionRows,
            String rawOutput
    ) {
    }

    ScriptOutcome execute(List<String> safeArgs, long timeoutSeconds);
}
