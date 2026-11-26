package com.xiaomi.eagle.mq;

import org.springframework.stereotype.Component;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 结果消息队列 —— MVP 版的 RocketMQ。
 *
 * <p>作用与原项目一致：<b>削峰填谷</b>，避免高并发批量直写检索层超时 / 失败。
 */
@Component
public class ResultQueue {

    private final BlockingQueue<ResultMessage> queue = new LinkedBlockingQueue<>(50000);
    private final AtomicLong produced = new AtomicLong();
    private final AtomicLong consumed = new AtomicLong();

    /** 投递（生产者）。 */
    public boolean submit(ResultMessage message) {
        produced.incrementAndGet();
        return queue.offer(message);
    }

    /** 批量投递。 */
    public int submitAll(java.util.Collection<ResultMessage> messages) {
        int n = 0;
        for (ResultMessage m : messages) {
            if (submit(m)) {
                n++;
            } else {
                // 队列满时退避重试，避免批量导入时静默丢消息
                try {
                    if (queue.offer(m, 500, TimeUnit.MILLISECONDS)) {
                        n++;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return n;
    }

    /** 消费（消费者线程）。 */
    public ResultMessage poll(long timeout, TimeUnit unit) throws InterruptedException {
        ResultMessage m = queue.poll(timeout, unit);
        if (m != null) {
            consumed.incrementAndGet();
        }
        return m;
    }

    public int size() {
        return queue.size();
    }

    public long produced() {
        return produced.get();
    }

    public long consumed() {
        return consumed.get();
    }
}
