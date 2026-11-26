package com.xiaomi.eagle.search.es;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.TagRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 关系库评论 → 索引文档。
 *
 * <p>标签路径在这里拼好（一级 / 二级 / 三级 / 四级），查询端不必再回表；标签层级与极性来自维表，
 * 维表仍在关系库（文档要求：关系库继续管维表与导入记录）。
 */
@Component
public class ReviewDocumentMapper {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final AtomicInteger SEQ = new AtomicInteger();

    private final CommentTagRepository commentTagRepository;
    private final TagRepository tagRepository;

    public ReviewDocumentMapper(CommentTagRepository commentTagRepository, TagRepository tagRepository) {
        this.commentTagRepository = commentTagRepository;
        this.tagRepository = tagRepository;
    }

    /** 版本号单调递增：毫秒 * 1000 + 序号，保证同毫秒内的多次变更也有先后。 */
    public long nextVersion() {
        return System.currentTimeMillis() * 1000 + Math.floorMod(SEQ.getAndIncrement(), 1000);
    }

    public ReviewDocument toDocument(Comment comment, String datasetKey, long version) {
        List<CommentTag> links = commentTagRepository.findByCommentId(comment.getId());
        List<ReviewDocument.TagRef> tags = new ArrayList<>();
        if (!links.isEmpty()) {
            Map<Long, Tag> all = new LinkedHashMap<>();
            tagRepository.findAll().forEach(t -> all.put(t.getId(), t));
            for (CommentTag link : links) {
                Tag tag = all.get(link.getTagId());
                if (tag == null) {
                    continue;
                }
                tags.add(new ReviewDocument.TagRef(tag.getId(), tag.getName(),
                        tag.getLevel() == null ? 4 : tag.getLevel(), tag.getPolarity(),
                        path(tag, all)));
            }
        }
        LocalDate bizDate = comment.getPublishTime() == null ? null : comment.getPublishTime().toLocalDate();
        return new ReviewDocument(
                comment.getId(),
                comment.getPlatformCommentId(),
                datasetKey,
                comment.getBatchNo(),
                ReviewDocument.industryOf(datasetKey),
                ReviewDocument.isDemo(datasetKey),
                comment.getSku(),
                comment.getProductId(),
                comment.getBrandId(),
                comment.getCategoryId(),
                comment.getChannelId(),
                comment.getModuleName(),
                comment.getSource(),
                comment.getSentiment() == null ? 0 : comment.getSentiment(),
                comment.getSentimentLabel(),
                comment.getScore(),
                comment.getPublishTime(),
                bizDate,
                comment.getContent(),
                Boolean.TRUE.equals(comment.getAppended()),
                false,
                version,
                tags);
    }

    private String path(Tag tag, Map<Long, Tag> all) {
        List<String> names = new ArrayList<>();
        Tag current = tag;
        int guard = 0;
        while (current != null && guard++ < 10) {
            names.add(0, current.getName());
            current = current.getParentId() == null ? null : all.get(current.getParentId());
        }
        return String.join(" / ", names);
    }
}
