package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.official.OfficialDatasetKeys;
import com.xiaomi.eagle.official.OfficialTimes;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 载体评论落库（{@code fact_comment}）。
 *
 * <p>为什么不复用 {@code CommentRepository}/{@code ReviewImportService}：官方通道要的是
 * "按 platformCommentId 幂等 upsert + engine 归属校验"，而导入服务按批次事务整批写、
 * 还会触发清洗与打标。这里只做最小动作：没有就插，有就校验 engine 后复用 id。
 *
 * <p><b>engine 归属校验（规格 R5）</b>：同名 {@code platform_comment_id} 若属于
 * {@code excel-import} 等其他引擎，说明这条评论已经被别的数据集占用——直接冲突，
 * 不能把官方结论挂到别人身上，更不能覆盖。
 */
@Slf4j
@Component
public class JdbcOfficialCarrier implements OfficialCarrierPort {

    private static final String SELECT = "SELECT id, engine FROM fact_comment WHERE platform_comment_id = ?";
    private static final String INSERT = "INSERT INTO fact_comment "
            + "(platform_comment_id, content, score, sentiment, sentiment_label, sku, is_append, source, engine, "
            + "publish_time, created_at, batch_no) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";

    private final JdbcTemplate jdbc;

    public JdbcOfficialCarrier(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public long ensure(OfficialProjectionTask task) {
        String platformCommentId = task.platformCommentId();
        if (!StringUtils.hasText(platformCommentId)) {
            throw new CarrierConflict("缺 platformCommentId，无法定位载体");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(SELECT, platformCommentId);
        if (rows.size() > 1) {
            throw new CarrierConflict("platformCommentId=" + platformCommentId + " 命中 " + rows.size()
                    + " 条载体，数据异常");
        }
        if (rows.size() == 1) {
            return existing(rows.get(0), platformCommentId);
        }
        try {
            jdbc.update(INSERT, platformCommentId, task.content() == null ? "" : task.content(), task.score(),
                    task.sentiment(), label(task), task.sku(), Boolean.FALSE, task.source(),
                    OfficialDatasetKeys.OFFICIAL_ENGINE, timestamp(task), Timestamp.valueOf(LocalDateTime.now()),
                    task.batchNo());
        } catch (DuplicateKeyException race) {
            log.info("载体并发插入，回读既有行 platformCommentId={}", platformCommentId);
        }
        List<Map<String, Object>> after = jdbc.queryForList(SELECT, platformCommentId);
        if (after.isEmpty()) {
            throw new IllegalStateException("载体写入后仍读不到 platformCommentId=" + platformCommentId);
        }
        return existing(after.get(0), platformCommentId);
    }

    private long existing(Map<String, Object> row, String platformCommentId) {
        Object engine = row.get("engine");
        if (engine != null && !OfficialDatasetKeys.OFFICIAL_ENGINE.equals(String.valueOf(engine))) {
            throw new CarrierConflict("platformCommentId=" + platformCommentId + " 已属于引擎 "
                    + engine + "，拒绝写入官方结论（数据集归属冲突）");
        }
        return ((Number) row.get("id")).longValue();
    }

    private String label(OfficialProjectionTask task) {
        return StringUtils.hasText(task.sentimentLabel()) ? task.sentimentLabel() : "中评";
    }

    private Timestamp timestamp(OfficialProjectionTask task) {
        LocalDateTime publish = OfficialTimes.parse(task.publishTime());
        return publish == null ? null : Timestamp.valueOf(publish);
    }
}
