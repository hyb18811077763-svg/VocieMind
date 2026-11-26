package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 演示数据集元信息。 */
@Tag(name = "00-演示数据集", description = "美妆模拟数据集版本与默认日期")
@RestController
@RequestMapping("/api/demo")
public class DemoDatasetController {

    private final BeautyDemoDatasetService datasetService;
    private final com.xiaomi.eagle.service.StatisticsService statisticsService;

    private final com.xiaomi.eagle.query.QueryReadService queries;

    public DemoDatasetController(BeautyDemoDatasetService datasetService,
            com.xiaomi.eagle.service.StatisticsService statisticsService) {
        this(datasetService, statisticsService, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DemoDatasetController(BeautyDemoDatasetService datasetService,
            com.xiaomi.eagle.service.StatisticsService statisticsService,
            com.xiaomi.eagle.query.QueryReadService queries) {
        this.datasetService=datasetService;this.statisticsService=statisticsService;this.queries=queries;
    }

    @org.springframework.beans.factory.annotation.Value("${eagle.query.dataset-key:ds:美妆:official}")
    private String defaultDatasetKey;

    /** 兼容内部调用：仍使用服务端配置的数据集，绝不把所有域混算。 */
    public ApiResponse<ViewModels.DatasetView> dataset() { return dataset(null); }

    @Operation(summary = "当前选择的数据集元信息")
    @GetMapping("/dataset")
    public ApiResponse<ViewModels.DatasetView> dataset(
            @org.springframework.web.bind.annotation.RequestParam(required=false) String datasetKey) {
        String key = datasetKey == null || datasetKey.isBlank() ? defaultDatasetKey : datasetKey;
        ViewModels.DatasetView view = key == null ? datasetService.current() : datasetService.currentForDataset(key);
        if (queries != null) {
            // ① 与首页共用 L6 搜索视图，正式数据和演示数据不能借另一条旧索引的计数。
            var request = new com.xiaomi.eagle.query.QueryRequest(key, null, null, null, null,
                    java.util.List.of(), view.getStartDate(), view.getEndDate() == null ? null : view.getEndDate().plusDays(1),
                    null, null, "DAY", java.util.List.of("T"), java.util.List.of(), null, false,
                    1, 1, null, com.xiaomi.eagle.query.QueryRequest.ALL_PRODUCTS);
            view.setCommentCount(queries.metrics(request).sample().total());
        } else {
            var query = new com.xiaomi.eagle.dto.MetricQuery();query.setDatasetKey(key);
            view.setCommentCount(statisticsService.overview(query).getTotalComments());
        }
        return ApiResponse.ok(view);
    }
}
