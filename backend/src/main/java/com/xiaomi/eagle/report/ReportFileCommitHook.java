package com.xiaomi.eagle.report;

/**
 * 文件状态提交前的钩子：生产为空实现，测试用来重放「对象已上传但状态没提交」。
 *
 * <p>这不是给业务留的扩展点，而是把最容易出错的一步（OSS 写成功、DB 事务没提交）
 * 变成可测试的接缝——只靠线上偶发故障是发现不了这个问题的。
 */
public interface ReportFileCommitHook {

    void beforeCommit(ReportFile file, String executionToken);
}
