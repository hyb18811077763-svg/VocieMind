package com.xiaomi.eagle.mq;

/**
 * 识别结果入库消息。
 *
 * <p>对应 RocketMQ 的一条 Message：开放接口写完结果库后投递，消费者异步写搜索引擎文档。
 */
public record ResultMessage(Long commentId,
                             String platformCommentId,
                             String content,
                             String sku,
                             String productTitle,
                             String brandName,
                             String categoryName,
                             String channelName,
                             Integer sentiment,
                             String sentimentLabel,
                             java.time.LocalDateTime publishTime,
                             String tagNames) {
}
