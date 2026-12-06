package com.xiaomi.eagle.report;

/**
 * 同一报告版本写入不同内容：不覆盖、不回退，直接报冲突。
 *
 * <p>典型场景是「Mongo 已写、MySQL 未提交」后恢复时，用新一次取数的结果补发布——
 * 那已经不是同一份数据，必须失败让人介入，而不是悄悄替换掉已写正文。
 */
public class ReportContentConflictException extends RuntimeException {

    public ReportContentConflictException(String message) {
        super(message);
    }
}
