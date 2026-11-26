package com.xiaomi.eagle.collect.contract;

import java.time.ZoneId;

/**
 * 采集层 V3 的数据契约常量。
 *
 * <p>老板（caifeng-crawler）与员工（micrawler）首版部署在同一应用内，但只通过两个 Topic
 * 交互：任务 Topic 由老板发出、员工消费；结果 Topic 由员工发出、老板消费。
 * 两侧共享这里的 Topic 名、消费者组名与 Schema 版本，避免各写一份字符串对不上。
 */
public final class CollectContracts {

    /** 消息契约版本；不兼容变更时升版本，消费方按版本拒绝而不是猜字段。 */
    public static final int SCHEMA_VERSION = 3;

    /** 任务 Topic：老板 → 员工。 */
    public static final String TOPIC_TASK = "voicemind-crawl-task";

    /** 结果 Topic：员工 → 老板。 */
    public static final String TOPIC_RESULT = "voicemind-crawl-result";

    /** 员工侧消费者组；同一组内多实例分摊任务，组内并发受配置限制。 */
    public static final String CONSUMER_GROUP_EMPLOYEE = "voicemind-micrawler-v3";

    /** 老板侧结果消费者组。 */
    public static final String CONSUMER_GROUP_BOSS = "voicemind-caifeng-v3";

    /** 采集业务日统一按北京时间切分分区，避免跨时区把同一天拆成两个分区。 */
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** 任务终态：成功。 */
    public static final String TASK_SUCCESS = "SUCCESS";

    /** 任务终态：部分成功（结果可归档但存在无效记录）。 */
    public static final String TASK_PARTIAL = "PARTIAL";

    /** 任务终态：失败。 */
    public static final String TASK_FAILED = "FAILED";

    private CollectContracts() {
    }
}
