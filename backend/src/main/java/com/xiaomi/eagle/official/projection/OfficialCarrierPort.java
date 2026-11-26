package com.xiaomi.eagle.official.projection;

/**
 * 载体评论（{@code fact_comment}）写入端口。
 *
 * <p>ES 文档 {@code _id} 必须是 {@code fact_comment.id}（规格 C1），所以投影前必须先有载体行；
 * 载体按 {@code platform_comment_id}（{@code off:<source>:<cid>}）幂等 upsert。
 *
 * <p>R5 引擎校验：若同名 platformCommentId 的载体 {@code engine} 不是 {@code nlp-official}，
 * 说明命中了别人（Excel 导入）的行——必须抛冲突，绝不能把官方结论写进别人的数据集。
 */
public interface OfficialCarrierPort {

    /**
     * 幂等落载体并返回 id。
     *
     * @throws CarrierConflict 同名载体属于其他引擎/数据集（不可重试，必须人工确认）
     */
    long ensure(OfficialProjectionTask task);

    /** 载体冲突：不是异常故障，而是数据归属冲突，投影侧要隔离而不是重试。 */
    class CarrierConflict extends RuntimeException {
        public CarrierConflict(String message) {
            super(message);
        }
    }
}
