package com.xiaomi.eagle.service;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.repository.AlertRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预警试算与命中证据：只读，不落任何记录。
 *
 * <p>试算与正式扫描必须用同一套口径（{@link StatisticsService#overview} 与
 * {@link CommentService#search}），否则「试算是好的、正式却报警」——用户第一反应是不再信任预警。
 * 这里唯一的额外逻辑是「最小样本量」：样本不足时不判断，明确告诉用户样本量不够。
 *
 * <p>命中证据绑定预警记录自己的时间窗与目标，而不是「当前筛选条件」：预警是历史事实，
 * 事后改筛选不该改变当时命中的评论集合。
 */
@Service
@RequiredArgsConstructor
public class WarningTrialService {

    private static final int MAX_SAMPLES = 5;
    private static final int MAX_TAGS = 6;

    private final StatisticsService statisticsService;
    private final CommentService commentService;
    private final AlertRecordRepository alertRecordRepository;
    private final com.xiaomi.eagle.repository.CategoryRepository categoryRepository;

    /** 试算入参。阈值与最小样本量由页面填，缺省按 5% / 20 条。 */
    public record TrialRequest(String sku, Long categoryId, Long channelId, LocalDate startDate,
                               LocalDate endDate, Double threshold, Integer minSample, String datasetKey) {
        /** 兼容旧调用：不带数据集时按配置的演示数据集试算。 */
        public TrialRequest(String sku, Long categoryId, Long channelId, LocalDate startDate,
                            LocalDate endDate, Double threshold, Integer minSample) {
            this(sku, categoryId, channelId, startDate, endDate, threshold, minSample, null);
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> trial(TrialRequest request) {
        LocalDate end = request.endDate() == null
                ? LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1) : request.endDate();
        LocalDate start = request.startDate() == null ? end.minusDays(6) : request.startDate();
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days < 1 || days > 366) {
            throw new IllegalArgumentException("日期范围应为 1 至 366 天");
        }
        double threshold = request.threshold() == null ? 5.0d : request.threshold();
        int minSample = request.minSample() == null ? 20 : Math.max(1, request.minSample());

        String datasetKey = com.xiaomi.eagle.search.es.DatasetScope.resolve(request.datasetKey(),
                com.xiaomi.eagle.search.es.DatasetScope.configured());
        MetricQuery query = new MetricQuery();
        query.setDatasetKey(datasetKey);
        query.setSku(request.sku());
        query.setCategoryId(request.categoryId());
        query.setChannelId(request.channelId());
        query.setStartDate(start);
        query.setEndDate(end);
        ViewModels.Overview overview = statisticsService.overview(query);
        long total = overview.getTotalComments() == null ? 0 : overview.getTotalComments();
        long bad = overview.getBadCount() == null ? 0 : overview.getBadCount();
        Double badRate = overview.getBadRate();

        List<String> reasons = new ArrayList<>();
        boolean enoughSample = total >= minSample;
        boolean hit = false;
        if (!enoughSample) {
            reasons.add("样本量 " + total + " 条，低于最小样本量 " + minSample + " 条，试算不判定");
        } else if (badRate == null) {
            reasons.add("窗口内没有可计算的差评率");
        } else if (badRate > threshold) {
            hit = true;
            reasons.add(String.format("差评率 %.2f%% 高于阈值 %.2f%%", badRate, threshold));
        } else {
            reasons.add(String.format("差评率 %.2f%% 未超过阈值 %.2f%%", badRate, threshold));
        }

        MetricQuery negative = new MetricQuery();
        negative.setDatasetKey(datasetKey);
        negative.setSku(request.sku());
        negative.setCategoryId(request.categoryId());
        negative.setChannelId(request.channelId());
        negative.setStartDate(start);
        negative.setEndDate(end);
        negative.setSentiment(-1);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("window", Map.of("start", start.toString(), "end", end.toString(), "days", days,
                "datasetKey", datasetKey));
        result.put("sample", total);
        result.put("minSample", minSample);
        result.put("badCount", bad);
        result.put("badRate", badRate);
        result.put("psi", overview.getPsi());
        result.put("threshold", threshold);
        result.put("hit", hit);
        result.put("reasons", reasons);
        result.put("tags", tags(negative));
        result.put("samples", samples(negative));
        return result;
    }

    /** 预警记录的证据：指标/阈值来自记录本身，评论按记录的时间窗与目标重新取。 */
    @Transactional(readOnly = true)
    public Map<String, Object> evidence(Long alertId) {
        AlertRecord record = alertRecordRepository.findById(alertId)
                .orElseThrow(() -> new IllegalArgumentException("预警记录不存在：" + alertId));
        MetricQuery query = new MetricQuery();
        if ("SKU".equalsIgnoreCase(record.getDimension())) {
            query.setSku(record.getTargetName());
        } else if ("CLASS".equalsIgnoreCase(record.getDimension())) {
            // 品类维度按名字回查主键；查不到就退化为按全量取证据，页面会显示「范围不可还原」。
            categoryRepository.findFirstByNameAndLevel(record.getTargetName(), 1)
                    .ifPresent(category -> query.setCategoryId(category.getId()));
        }
        // 证据以触发记录附带的范围为准：记录快照里存了当时的 datasetKey。
        query.setDatasetKey(datasetKeyOf(record));
        LocalDate start = record.getWindowStart();
        LocalDate end = record.getWindowEnd();
        if (start != null && end != null) {
            query.setStartDate(start);
            query.setEndDate(end);
        }
        query.setSentiment(-1);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("alertId", record.getId());
        result.put("ruleName", record.getRuleName());
        result.put("dimension", record.getDimension());
        result.put("target", record.getTargetName());
        result.put("metricName", record.getMetricName());
        result.put("metricValue", record.getMetricValue());
        result.put("threshold", record.getThreshold());
        result.put("level", record.getLevel());
        result.put("message", record.getMessage());
        result.put("factSnapshot", record.getFactSnapshot());
        result.put("window", Map.of(
                "start", start == null ? "" : start.toString(),
                "end", end == null ? "" : end.toString()));
        result.put("samples", samples(query));
        result.put("tags", tags(query));
        return result;
    }

    /** 从触发快照里取数据集；老记录没有该字段时回落当前配置的演示数据集。 */
    private String datasetKeyOf(AlertRecord record) {
        String fallback = com.xiaomi.eagle.search.es.DatasetScope.configured();
        String snapshot = record.getFactSnapshot();
        if (snapshot == null || snapshot.isBlank()) {
            return fallback;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(snapshot);
            String key = node.path("datasetKey").asText("");
            return com.xiaomi.eagle.search.es.DatasetScope.resolve(key, fallback);
        } catch (Exception e) {
            return fallback;
        }
    }

    private List<Map<String, Object>> samples(MetricQuery query) {
        List<Map<String, Object>> samples = new ArrayList<>();
        try {
            ViewModels.SearchResult result = commentService.search(null, query, 1, MAX_SAMPLES);
            for (ViewModels.CommentView view : result.getRecords()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", view.getId());
                row.put("content", view.getContent());
                row.put("sentimentLabel", view.getSentimentLabel());
                row.put("publishTime", view.getPublishTime());
                row.put("sku", view.getSku());
                samples.add(row);
            }
        } catch (RuntimeException e) {
            // 证据取不到不应该让整个详情 500：页面上会显示「暂无评论证据」。
            return List.of();
        }
        return samples;
    }

    private List<Map<String, Object>> tags(MetricQuery query) {
        List<Map<String, Object>> tags = new ArrayList<>();
        try {
            ViewModels.SearchResult result = commentService.search(null, query, 1, 100);
            Map<String, Long> counter = new LinkedHashMap<>();
            for (ViewModels.CommentView view : result.getRecords()) {
                if (view.getTags() == null) {
                    continue;
                }
                for (String tag : view.getTags()) {
                    counter.merge(tag, 1L, Long::sum);
                }
            }
            counter.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(MAX_TAGS)
                    .forEach(e -> tags.add(Map.of("name", e.getKey(), "count", e.getValue())));
        } catch (RuntimeException e) {
            return List.of();
        }
        return tags;
    }
}
