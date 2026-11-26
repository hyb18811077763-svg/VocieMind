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
@RequiredArgsConstructor
public class DemoDatasetController {

    private final BeautyDemoDatasetService datasetService;

    @Operation(summary = "当前演示数据集")
    @GetMapping("/dataset")
    public ApiResponse<ViewModels.DatasetView> dataset() {
        return ApiResponse.ok(datasetService.current());
    }
}
