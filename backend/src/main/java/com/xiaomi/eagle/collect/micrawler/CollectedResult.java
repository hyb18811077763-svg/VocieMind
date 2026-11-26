package com.xiaomi.eagle.collect.micrawler;

import com.xiaomi.eagle.collect.contract.CollectResultMessage;

import java.util.List;

/**
 * 员工侧采集产物（适配器输出）。
 *
 * <p>不含任何 WebMagic 类型：框架只活在 {@link WebMagicSourceCollector} 内部，
 * 这样换下载器不影响结果消息组装。
 */
public record CollectedResult(String sourceProductId,
                              String title,
                              String payload,
                              List<CollectResultMessage.ResultComment> comments,
                              int pages,
                              boolean truncated) {
}
