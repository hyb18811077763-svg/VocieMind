package com.xiaomi.eagle.report;

/**
 * 通知通道：发布成功 / 数据超时 / 最终失败。
 *
 * <p>实现必须「抛异常表示没送达」：投递状态由 {@link ReportNotificationService} 统一记账，
 * 通道自己不改日报发布状态。
 */
public interface ReportNotifier {

    void send(ReportNotification notification);

    String channel();
}
