package com.xiaomi.eagle.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 关系库正文存储（首版默认）：正文就写在 {@code report_version.payload}。
 *
 * <p>写库发生在发布事务里，失败即回滚，指针留在旧版本——正是「正文写入失败时旧版仍可读」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "eagle.report.body-store", havingValue = "rdb", matchIfMissing = true)
public class RdbReportBodyStore implements ReportBodyStore {

    @Override
    public void write(ReportVersion version, String body) {
        version.setPayload(body);
        version.setStorage("RDB");
    }

    @Override
    public String read(ReportVersion version) {
        return version.getPayload();
    }

    @Override
    public String kind() {
        return "RDB";
    }
}
