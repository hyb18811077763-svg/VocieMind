package com.xiaomi.eagle.sparkexec;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 生产受控脚本调用实现：
 * <ul>
 *   <li>严禁拼接任意 Shell 字符串，使用 {@link ProcessBuilder} 直接指定仓库内受版本控制的 {@code run-governance.sh}；</li>
 *   <li>参数严格白名单校验（仅允许 {@code --force}、{@code --dry-run} 或合法 {@code --datasetKey=...}）；</li>
 *   <li>解析脚本输出的结构化 {@code GOV_STATUS}、{@code GOV_VERSION} 与可读分区行数。</li>
 * </ul>
 */
@Slf4j
@Component
public class ProcessSparkScriptRunner implements SparkScriptRunner {

    private static final Pattern SAFE_DATASET_ARG = Pattern.compile("^--datasetKey=[A-Za-z0-9:_-]{1,80}$");
    private static final Pattern STATUS_LINE = Pattern.compile("GOV_STATUS=([A-Z_]+)(?:\\s+version=(\\d+))?(?:\\s+rows=(\\d+))?");
    private static final Pattern VERSION_LINE = Pattern.compile("GOV_VERSION=(\\d+)");

    private final Path scriptPath;

    public ProcessSparkScriptRunner(
            @Value("${voicemind.spark.script-path:./spark-governance/run-governance.sh}") String configuredPath) {
        this.scriptPath = Path.of(configuredPath).toAbsolutePath().normalize();
    }

    @Override
    public ScriptOutcome execute(List<String> safeArgs, long timeoutSeconds) {
        if (!Files.isRegularFile(scriptPath)) {
            return new ScriptOutcome(false, 20, "SUBMIT_FAILED", null, null,
                    "Governance script not found: " + scriptPath);
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("/bin/bash");
        cmd.add(scriptPath.toString());
        if (safeArgs != null) {
            for (String arg : safeArgs) {
                if (arg == null || arg.isBlank()) {
                    continue;
                }
                String a = arg.trim();
                if ("--force".equals(a) || "--dry-run".equals(a) || SAFE_DATASET_ARG.matcher(a).matches()) {
                    cmd.add(a);
                } else {
                    return new ScriptOutcome(false, 20, "SUBMIT_FAILED", null, null,
                            "Rejected unsafe governance argument: " + a);
                }
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        StringBuilder output = new StringBuilder();
        try {
            Process proc = pb.start();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (output) {
                            output.append(line).append('\n');
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "spark-gov-stdout");
            reader.setDaemon(true);
            reader.start();

            boolean finished = proc.waitFor(Math.max(5L, timeoutSeconds), TimeUnit.SECONDS);
            if (!finished) {
                // 超时后任务可能仍在容器内运行：返回 timedOut=true，交由编排器登记 RUNNING_TIMEOUT 并在后续补跑时先对账状态
                return new ScriptOutcome(true, -1, "RUNNING_TIMEOUT", null, null, tail(output.toString(), 1500));
            }
            reader.join(2000L);
            int code = proc.exitValue();
            String raw = output.toString();
            return parseOutcome(code, raw);
        } catch (InterruptedException ex) {
            // 调度取消可能只中断宿主线程，容器内作业仍需先人工核对。
            Thread.currentThread().interrupt();
            return new ScriptOutcome(true, -1, "RUNNING_TIMEOUT", null, null, "治理提交线程被中断");
        } catch (Exception e) {
            log.warn("spark governance script process failed: {}", e.getMessage());
            return new ScriptOutcome(false, 20, "SUBMIT_FAILED", null, null, e.getMessage());
        }
    }

    static ScriptOutcome parseOutcome(int exitCode, String rawOutput) {
        String status = null;
        Long version = null;
        Long rows = null;
        Matcher vm = VERSION_LINE.matcher(rawOutput == null ? "" : rawOutput);
        while (vm.find()) {
            version = Long.parseLong(vm.group(1));
        }
        Matcher sm = STATUS_LINE.matcher(rawOutput == null ? "" : rawOutput);
        while (sm.find()) {
            status = sm.group(1);
            if (sm.group(2) != null) {
                version = Long.parseLong(sm.group(2));
            }
            if (sm.group(3) != null) {
                rows = Long.parseLong(sm.group(3));
            }
        }
        if (status == null) {
            if (exitCode == 21) {
                status = "HIVE_REGISTER_FAILED";
            } else if (exitCode != 0) {
                status = "SUBMIT_FAILED";
            } else if (version != null) {
                status = "SUCCEEDED";
            } else {
                status = "NO_NEW_ARCHIVES";
            }
        }
        return new ScriptOutcome(false, exitCode, status, version, rows, tail(rawOutput, 1500));
    }

    private static String tail(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(s.length() - maxLen);
    }
}
