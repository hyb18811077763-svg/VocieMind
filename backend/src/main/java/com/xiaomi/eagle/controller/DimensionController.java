package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AlertRule;
import com.xiaomi.eagle.entity.Brand;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Channel;
import com.xiaomi.eagle.entity.Company;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.service.AlertService;
import com.xiaomi.eagle.service.DimensionService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 鹦鹉后台 —— 维护品类 / 品牌 / 公司 / 渠道 / 商品 / 标签等基础数据。
 */
@io.swagger.v3.oas.annotations.tags.Tag(name = "04-鹦鹉后台", description = "维表维护：品类 / 品牌 / 公司 / 渠道 / 商品 / 标签 / 预警规则")
@RestController
@RequestMapping("/api/dimensions")
@RequiredArgsConstructor
public class DimensionController {

    private final DimensionService dimensionService;
    private final AlertService alertService;

    @Operation(summary = "平台筛选器可选项")
    @GetMapping("/filters")
    public ApiResponse<ViewModels.FilterOptions> filters() {
        return ApiResponse.ok(dimensionService.filterOptions());
    }

    // ------------------------------------------------------------ 品类

    @GetMapping("/categories")
    public ApiResponse<List<Category>> categories() {
        return ApiResponse.ok(dimensionService.categories());
    }

    @PostMapping("/categories")
    public ApiResponse<Category> saveCategory(@RequestBody Category category) {
        return ApiResponse.ok(dimensionService.saveCategory(category));
    }

    @DeleteMapping("/categories/{id}")
    public ApiResponse<Void> deleteCategory(@PathVariable Long id) {
        dimensionService.deleteCategory(id);
        return ApiResponse.ok();
    }

    // ------------------------------------------------------------ 品牌 / 公司

    @GetMapping("/brands")
    public ApiResponse<List<Brand>> brands() {
        return ApiResponse.ok(dimensionService.brands());
    }

    @PostMapping("/brands")
    public ApiResponse<Brand> saveBrand(@RequestBody Brand brand) {
        return ApiResponse.ok(dimensionService.saveBrand(brand));
    }

    @DeleteMapping("/brands/{id}")
    public ApiResponse<Void> deleteBrand(@PathVariable Long id) {
        dimensionService.deleteBrand(id);
        return ApiResponse.ok();
    }

    @GetMapping("/companies")
    public ApiResponse<List<Company>> companies() {
        return ApiResponse.ok(dimensionService.companies());
    }

    @PostMapping("/companies")
    public ApiResponse<Company> saveCompany(@RequestBody Company company) {
        return ApiResponse.ok(dimensionService.saveCompany(company));
    }

    @DeleteMapping("/companies/{id}")
    public ApiResponse<Void> deleteCompany(@PathVariable Long id) {
        dimensionService.deleteCompany(id);
        return ApiResponse.ok();
    }

    // ------------------------------------------------------------ 渠道

    @GetMapping("/channels")
    public ApiResponse<List<Channel>> channels() {
        return ApiResponse.ok(dimensionService.channels());
    }

    @PostMapping("/channels")
    public ApiResponse<Channel> saveChannel(@RequestBody Channel channel) {
        return ApiResponse.ok(dimensionService.saveChannel(channel));
    }

    @DeleteMapping("/channels/{id}")
    public ApiResponse<Void> deleteChannel(@PathVariable Long id) {
        dimensionService.deleteChannel(id);
        return ApiResponse.ok();
    }

    // ------------------------------------------------------------ 商品

    @GetMapping("/products")
    public ApiResponse<List<Product>> products() {
        return ApiResponse.ok(dimensionService.products());
    }

    @PostMapping("/products")
    public ApiResponse<Product> saveProduct(@RequestBody Product product) {
        return ApiResponse.ok(dimensionService.saveProduct(product));
    }

    @DeleteMapping("/products/{id}")
    public ApiResponse<Void> deleteProduct(@PathVariable Long id) {
        dimensionService.deleteProduct(id);
        return ApiResponse.ok();
    }

    // ------------------------------------------------------------ 标签

    @GetMapping("/tags")
    public ApiResponse<List<Tag>> tags() {
        return ApiResponse.ok(dimensionService.tags());
    }

    @GetMapping("/tags/tree")
    public ApiResponse<List<ViewModels.TagNode>> tagTree() {
        return ApiResponse.ok(dimensionService.tagTreeAll());
    }

    @PostMapping("/tags")
    public ApiResponse<Tag> saveTag(@RequestBody Tag tag) {
        return ApiResponse.ok(dimensionService.saveTag(tag));
    }

    @DeleteMapping("/tags/{id}")
    public ApiResponse<Void> deleteTag(@PathVariable Long id) {
        dimensionService.deleteTag(id);
        return ApiResponse.ok();
    }

    // ------------------------------------------------------------ 预警规则

    @GetMapping("/alert-rules")
    public ApiResponse<List<ViewModels.AlertRuleView>> alertRules() {
        return ApiResponse.ok(alertService.rules());
    }

    @PostMapping("/alert-rules")
    public ApiResponse<ViewModels.AlertRuleView> saveAlertRule(@RequestBody AlertRule rule) {
        return ApiResponse.ok(alertService.saveRule(rule));
    }

    @DeleteMapping("/alert-rules/{id}")
    public ApiResponse<Void> deleteAlertRule(@PathVariable Long id) {
        alertService.deleteRule(id);
        return ApiResponse.ok();
    }
}
