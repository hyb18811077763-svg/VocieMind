package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 评论 ↔ 标签关联。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "fact_comment_tag", indexes = {
        @Index(name = "idx_ct_comment", columnList = "comment_id"),
        @Index(name = "idx_ct_tag", columnList = "tag_id"),
        @Index(name = "idx_ct_unique", columnList = "comment_id,tag_id", unique = true)
})
public class CommentTag {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "comment_id", nullable = false)
    private Long commentId;

    @Column(name = "tag_id", nullable = false)
    private Long tagId;

    public CommentTag(Long commentId, Long tagId) {
        this.commentId = commentId;
        this.tagId = tagId;
    }
}
