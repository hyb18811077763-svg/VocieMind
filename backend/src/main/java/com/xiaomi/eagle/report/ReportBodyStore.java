package com.xiaomi.eagle.report;

/**
 * 报告正文存储：首版放关系库，生产切 MongoDB。
 *
 * <p>为什么单独抽出来：发布要满足「正文写入成功且可读，才推进发布指针」。
 * 正文写到哪儿是部署决定的，但「先写正文、校验可读、再切指针」这个顺序不能因为换了存储而变。
 */
public interface ReportBodyStore {

    /** 幂等写入：同一版本 ID 重复写只保留一份。失败必须抛异常，让发布回滚。 */
    void write(ReportVersion version, String body);

    /** 读正文；读不到返回 null（发布时会当成写入失败）。 */
    String read(ReportVersion version);

    /** 存储类型：RDB / MONGO，记在版本上便于排查。 */
    String kind();
}
