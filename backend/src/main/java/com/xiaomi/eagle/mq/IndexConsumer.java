package com.xiaomi.eagle.mq;

import com.xiaomi.eagle.entity.CommentIndex;
import com.xiaomi.eagle.repository.CommentIndexRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 搜索引擎文档消费者。
 *
 * <p>对应原架构里的 RocketMQ Consumer：把消息转成 ES document（评论 id、内容、店铺、标签、时间、SA）。
 * MVP 落到 idx_comment 宽表，搜索走这张表，聚合仍走 fact_comment。
 *
 * <p>写入采用「攒批 + 空闲触发」策略：批量导入（如从评论语料初始化）时逐条 insert 会成为瓶颈，
 * 这里攒够一批或队列空闲时一次性 flush，兼顾吞吐与实时性。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IndexConsumer {

    /** 攒批大小。 */
    private static final int BATCH_SIZE = 500;
    /** 空闲多久强制 flush。 */
    private static final long IDLE_FLUSH_MS = 400L;

    private final ResultQueue queue;
    private final CommentIndexRepository indexRepository;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;
    private final List<CommentIndex> buffer = new ArrayList<>(BATCH_SIZE);

    @PostConstruct
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        worker = new Thread(this::loop, "eagle-index-consumer");
        worker.setDaemon(true);
        worker.start();
        log.info("搜索引擎文档消费者已启动");
    }

    private void loop() {
        while (running.get()) {
            try {
                ResultMessage m = queue.poll(IDLE_FLUSH_MS, TimeUnit.MILLISECONDS);
                if (m != null) {
                    buffer.add(toIndex(m));
                }
                // 队列里还有消息就继续攒，攒够一批或队列空了才落库
                if (buffer.size() >= BATCH_SIZE || (!buffer.isEmpty() && queue.size() == 0)) {
                    flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                flushQuietly();
                return;
            } catch (Exception e) {
                log.warn("索引写入失败: {}", e.getMessage());
                buffer.clear();
            }
        }
        flushQuietly();
    }

    private void flush() {
        if (buffer.isEmpty()) {
            return;
        }
        try {
            indexRepository.saveAll(buffer);
        } catch (Exception e) {
            log.warn("索引批量写入失败（{} 条）: {}", buffer.size(), e.getMessage());
        } finally {
            buffer.clear();
        }
    }

    private void flushQuietly() {
        try {
            flush();
        } catch (Exception e) {
            log.warn("索引收尾写入失败: {}", e.getMessage());
        }
    }

    private CommentIndex toIndex(ResultMessage m) {
        CommentIndex idx = new CommentIndex();
        idx.setCommentId(m.commentId());
        idx.setPlatformCommentId(m.platformCommentId());
        idx.setContent(m.content());
        idx.setSku(m.sku());
        idx.setProductTitle(m.productTitle());
        idx.setBrandName(m.brandName());
        idx.setCategoryName(m.categoryName());
        idx.setChannelName(m.channelName());
        idx.setSentiment(m.sentiment());
        idx.setSentimentLabel(m.sentimentLabel());
        idx.setPublishTime(m.publishTime());
        idx.setTagNames(m.tagNames());
        idx.setSearchText(String.join(" ", nullSafe(m.content()), nullSafe(m.sku()),
                nullSafe(m.productTitle()), nullSafe(m.tagNames()), nullSafe(m.brandName()),
                nullSafe(m.categoryName()), nullSafe(m.channelName())));
        return idx;
    }

    private String nullSafe(String s) {
        return s == null ? "" : s;
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
        }
    }
}
