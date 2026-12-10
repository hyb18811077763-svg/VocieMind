package com.xiaomi.eagle.query;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 查询侧业务就绪：与 AI 使用同一读目标（月索引或读别名）做存在性检查。
 * 关系库模式直接返回 ready；ES 模式在 H2 导入完成之外再等别名/投影就绪。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchReadinessService {

    public record Result(boolean ready, String reason, List<String> targets) {
        public static Result ok(List<String> targets) {
            return new Result(true, null, targets);
        }

        public static Result notReady(String reason) {
            return new Result(false, reason, List.of());
        }
    }

    private final QueryService queryService;

    @Value("${eagle.search.es.enabled:false}")
    private boolean esEnabled;

    /** 可选的同步覆盖账本：启用时用「预期/索引/待投影/失败」判断，而不是只看别名存在。 */
    @Autowired(required = false)
    private ObjectProvider<com.xiaomi.eagle.search.sync.ReviewSyncService> reviewSyncProvider;

    public Result check(LocalDate from, LocalDate to) {
        return check(null, from, to);
    }

    public Result check(String datasetKey, LocalDate from, LocalDate to) {
        if (!esEnabled) {
            return Result.ok(List.of("relational"));
        }
        LocalDate start = from == null ? LocalDate.now().minusDays(7) : from;
        LocalDate end = to == null ? LocalDate.now() : to;
        if (end.isBefore(start)) {
            end = start;
        }
        QueryTimeRange range = new QueryTimeRange(start.atStartOfDay(), end.plusDays(1).atStartOfDay());
        SearchView view = queryService.resolveSearchView(range);
        if (!view.missingIndices().isEmpty()) {
            return Result.notReady("ES 读目标未就绪，缺少：" + String.join(",", view.missingIndices()));
        }
        if (view.targets().isEmpty()) {
            return Result.notReady("ES 读目标为空，查询范围没有可读索引");
        }
        // ③ 别名存在不等于投影追平：按与看板/日报同一份 ReviewSyncService 覆盖账本核对窗口内每一天。
        com.xiaomi.eagle.search.sync.ReviewSyncService reviewSync =
                reviewSyncProvider == null ? null : reviewSyncProvider.getIfAvailable();
        if (datasetKey != null && !datasetKey.isBlank() && reviewSync != null && reviewSync.enabled()) {
            long days = ChronoUnit.DAYS.between(start, end) + 1;
            if (days > 31) {
                days = 31;
            }
            for (int i = 0; i < days; i++) {
                LocalDate day = start.plusDays(i);
                com.xiaomi.eagle.search.sync.ReviewSyncService.DayCoverage coverage =
                        reviewSync.coverage(datasetKey, day);
                if (!coverage.ready()) {
                    return Result.notReady("ES 索引覆盖未就绪 " + day + "：预期 " + coverage.expected()
                            + " / 可见 " + coverage.indexed() + " / 待投影 " + coverage.pending()
                            + " / 失败 " + coverage.failed() + "（" + coverage.message() + "）");
                }
            }
        }
        return Result.ok(view.targets());
    }
}
