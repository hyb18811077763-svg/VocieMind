package com.xiaomi.eagle.official.readiness;

/**
 * 治理修订端口：读当前<b>已完成</b>的治理版本（{@code gov_run} 里最大的 SUCCESS 版本）。
 *
 * <p>为什么就绪判定要看治理修订：同一批评论在不同治理版本下可能得出不同结论，
 * 迟到修订（上游重跑治理）会改变口径。调用方给出的预期修订（{@code scope.governanceRevision}）
 * 与当前修订不一致时，必须重新判定，不能让旧结论继续放行；
 * 读不到修订时只能说「无法核验」，不能当作「没有变化」。
 */
public interface OfficialGovernanceRevisionPort {

    /**
     * 当前治理修订（如 {@code "7"}）。
     *
     * @return 读不到（表不存在 / 尚无成功运行）返回 {@code null}，调用方按「未知」处理，不能当作 0
     * @throws RuntimeException 存储不可达：调用方必须降级为 UNKNOWN
     */
    String currentRevision(String datasetKey);
}
