package com.xiaomi.eagle.report;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 本地通道：结构化日志 + SENT 标记，演示环境默认走这里。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "eagle.report.notify-channel", havingValue = "log", matchIfMissing = true)
public class LogReportNotifier implements ReportNotifier {

    @Override
    public void send(ReportNotification notification) {
        log.info("report-notify type={} job={} msg={}",
                notification.getType(), notification.getJobId(), notification.getMessage());
    }

    @Override
    public String channel() {
        return "LOG";
    }
}
