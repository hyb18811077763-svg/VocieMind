package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.CommentTag;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CommentTagRepository extends JpaRepository<CommentTag, Long> {

    List<CommentTag> findByCommentId(Long commentId);

    @Modifying
    @Query("delete from CommentTag ct where ct.commentId = :commentId")
    void deleteByCommentId(@Param("commentId") Long commentId);

    @Query("select ct.tagId from CommentTag ct where ct.commentId = :commentId")
    List<Long> findTagIdsByCommentId(@Param("commentId") Long commentId);

    boolean existsByTagId(Long tagId);

    long countByTagId(Long tagId);

    /** 批量取评论命中的标签（名称 + 层级）。 */
    @Query("select ct.commentId, t.name, t.level from CommentTag ct, Tag t " +
            "where t.id = ct.tagId and ct.commentId in :commentIds")
    List<Object[]> findTagNamesByCommentIds(@Param("commentIds") List<Long> commentIds);
}
