package com.xiaomi.eagle.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.entity.AlertRule;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.AlertRecordRepository;
import com.xiaomi.eagle.repository.AlertRuleRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预警服务：指定完整业务日扫描、事件去重、处理闭环。
 *
 * <p>改规则不回改历史事件。自动扫描在美妆演示模式关闭，仅接受手工指定日期扫描。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertService {

    private final AlertRuleRepository alertRuleRepository;
    private final AlertRecordRepository alertRecordRepository;
    private final ProductRepository productRepository;
    private final StatisticsService statisticsService;
    private final AlertCaseService cases;
    private final BeautyDemoDatasetService datasetService;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public List<ViewModels.AlertRuleView> rules() {
        return alertRuleRepository.findAll().stream().map(this::toRuleView).toList();
    }

    @Transactional
    public ViewModels.AlertRuleView saveRule(AlertRule rule) {
        if (!StringUtils.hasText(rule.getName())) {
            throw new BusinessException("规则名称不能为空");
        }
        if (!StringUtils.hasText(rule.getRuleType())) {
            throw new BusinessException("规则类型不能为空");
        }
        if (rule.getThreshold() == null) {
            throw new BusinessException("阈值不能为空");
        }
        if ("NEGATIVE_RATIO".equals(rule.getRuleType())) {
            validateRatioThreshold(rule.getThreshold());
        }
        if (rule.getWindowDays() == null || rule.getWindowDays() < 1) {
            rule.setWindowDays(1);
        }
        if (rule.getMinSample() == null || rule.getMinSample() < 0) {
            rule.setMinSample(0);
        }
        if (rule.getTargetId() != null && "SKU".equalsIgnoreCase(rule.getDimension())) {
            Product product = productRepository.findById(rule.getTargetId())
                    .orElseThrow(() -> new BusinessException("规则目标商品不存在"));
            if (!StringUtils.hasText(rule.getTargetName())) {
                rule.setTargetName(product.getSku());
            }
        }
        return toRuleView(alertRuleRepository.save(rule));
    }

    /** 差评率阈值：0～100，最多 3 位小数。 */
    public static void validateRatioThreshold(BigDecimal threshold) {
        if (threshold.compareTo(BigDecimal.ZERO) < 0 || threshold.compareTo(new BigDecimal("100")) > 0) {
            throw new BusinessException("差评率阈值必须在 0～100 之间");
        }
        if (threshold.stripTrailingZeros().scale() > 3) {
            throw new BusinessException("差评率阈值最多 3 位小数");
        }
    }

    @Transactional
    public void deleteRule(Long id) {
        alertRuleRepository.deleteById(id);
    }

    /** 状态筛选在分页前执行，total 为筛选后的全量。 */
    @Transactional(readOnly = true)
    public PageResult<ViewModels.AlertRecordView> records(String status, int page, int size) {
        PageRequest pr = PageRequest.of(Math.max(page - 1, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<AlertRecord> result;
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            result = alertRecordRepository.findByStatusIgnoreCase(status, pr);
        } else {
            result = alertRecordRepository.findAll(pr);
        }
        return PageResult.of(result, this::toRecordView);
    }

    @Transactional(readOnly = true)
    public long pendingCount() {
        return alertRecordRepository.countByStatus("NEW");
    }

    /** 旧 handle 接口必须传版本，避免绕过乐观锁。 */
    @Transactional
    public ViewModels.AlertRecordView handle(Long id, String status, String user, String note, Long expectedVersion) {
        String next = "ACK".equals(status) ? "PROCESSING" : "CLOSED".equals(status) ? "RESOLVED" : status;
        return toRecordView(cases.update(id, next, user, user, note, expectedVersion));
    }

    @Transactional
    public ViewModels.ScanResult scan() {
        return scan(null);
    }

    /**
     * 按上海已结束的完整日扫描。无日期时使用 defaultScanDate。当天或未来拒绝。
     */
    @Transactional
    public ViewModels.ScanResult scan(LocalDate scanDate) {
        // 定时/接口/AI 都会进来：统一标注为预警取数，eagle.search.es.read.warning 才生效
        return com.xiaomi.eagle.search.es.ReviewReadScope.with(
                com.xiaomi.eagle.search.es.ReviewReadScope.Source.WARNING, () -> scanInternal(scanDate));
    }

    private ViewModels.ScanResult scanInternal(LocalDate scanDate) {
        ViewModels.DatasetView dataset = safeDataset();
        LocalDate today = LocalDate.now(BeautyDemoImportService.SHANGHAI);
        LocalDate day = scanDate;
        if (day == null) {
            day = dataset != null ? dataset.getDefaultScanDate() : today.minusDays(1);
        }
        if (!day.isBefore(today)) {
            throw new BusinessException("只能扫描上海时区已结束的完整日，不能扫描当天或未来：" + day);
        }
        int created = 0;
        int existing = 0;
        int skipped = 0;
        for (AlertRule rule : alertRuleRepository.findAll()) {
            if (!Boolean.TRUE.equals(rule.getEnabled())) {
                continue;
            }
            int window = rule.getWindowDays() == null ? 1 : rule.getWindowDays();
            LocalDate windowEnd = day;
            LocalDate windowStart = day.minusDays(window - 1L);
            MetricQuery q = new MetricQuery();
            // 扫描与试算、看板同一数据集口径；否则同名商品会把两个数据集的差评数加在一起。
            q.setDatasetKey(com.xiaomi.eagle.search.es.DatasetScope.configured());
            q.setStartDate(windowStart);
            q.setEndDate(windowEnd);
            applyTarget(rule, q);
            try {
                int[] result = switch (rule.getRuleType() == null ? "" : rule.getRuleType()) {
                    case "PSI_DROP" -> scanPsi(rule, q, windowStart, windowEnd);
                    case "NEGATIVE_RATIO" -> scanNegativeRate(rule, q, windowStart, windowEnd);
                    case "NEGATIVE_BURST" -> scanBurst(rule, q, windowStart, windowEnd);
                    default -> new int[]{0, 0, 1};
                };
                created += result[0];
                existing += result[1];
                skipped += result[2];
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                log.error("规则扫描失败: {}", rule.getName(), e);
                skipped++;
            }
        }
        return ViewModels.ScanResult.builder()
                .scanDate(day)
                .created(created)
                .existing(existing)
                .skipped(skipped)
                .message("扫描完成：新增 " + created + " 条，已存在 " + existing + " 条")
                .build();
    }

    private void applyTarget(AlertRule rule, MetricQuery q) {
        if (rule.getTargetId() == null) {
            return;
        }
        if ("SKU".equalsIgnoreCase(rule.getDimension()) || "PRODUCT".equalsIgnoreCase(rule.getDimension())) {
            q.setProductId(rule.getTargetId());
            productRepository.findById(rule.getTargetId()).ifPresent(p -> q.setSku(p.getSku()));
        } else if ("CATEGORY".equalsIgnoreCase(rule.getDimension())) {
            q.setCategoryId(rule.getTargetId());
        } else if ("BRAND".equalsIgnoreCase(rule.getDimension())) {
            q.setBrandId(rule.getTargetId());
        } else if ("CHANNEL".equalsIgnoreCase(rule.getDimension())) {
            q.setChannelId(rule.getTargetId());
        } else if ("TAG".equalsIgnoreCase(rule.getDimension())) {
            q.setTagId(rule.getTargetId());
        }
    }

    private int[] scanPsi(AlertRule rule, MetricQuery q, LocalDate start, LocalDate end) {
        int created = 0, existing = 0, skipped = 0;
        BigDecimal threshold = rule.getThreshold();
        int minSample = rule.getMinSample() == null ? 0 : rule.getMinSample();
        for (ViewModels.RankItem item : resolveTargets(rule, q)) {
            long total = item.getTotal() == null ? 0 : item.getTotal();
            if (total < minSample) {
                skipped++;
                continue;
            }
            if (item.getPsi() == null || threshold == null) {
                skipped++;
                continue;
            }
            BigDecimal exact = Metrics.psiExact(nz(item.getGoodCount()), nz(item.getBadCount()));
            if (exact == null || exact.compareTo(threshold) >= 0) {
                continue;
            }
            int r = upsert(rule, item, "情感指数", item.getPsi(), start, end,
                    String.format("商品 %s 在 %s 至 %s 情感指数 %s，低于阈值 %s。",
                            item.getName(), start, end, item.getPsi(), threshold.toPlainString()));
            if (r == 1) created++; else existing++;
        }
        return new int[]{created, existing, skipped};
    }

    private int[] scanNegativeRate(AlertRule rule, MetricQuery q, LocalDate start, LocalDate end) {
        int created = 0, existing = 0, skipped = 0;
        BigDecimal threshold = rule.getThreshold();
        int minSample = rule.getMinSample() == null ? 0 : rule.getMinSample();
        for (ViewModels.RankItem item : resolveTargets(rule, q)) {
            long good = nz(item.getGoodCount());
            long mid = nz(item.getMidCount());
            long bad = nz(item.getBadCount());
            long total = good + mid + bad;
            if (total < minSample) {
                skipped++;
                continue;
            }
            if (!Metrics.rateReaches(bad, total, threshold)) {
                continue;
            }
            Double display = Metrics.rate(bad, total);
            int r = upsert(rule, item, "差评率", display, start, end,
                    String.format("商品 %s 在 %s 差评 %d / 共 %d 条，差评率 %s%%，达到阈值 %s%%。",
                            item.getName(), start.equals(end) ? start.toString() : (start + " 至 " + end),
                            bad, total, display, threshold.toPlainString()));
            if (r == 1) created++; else existing++;
        }
        return new int[]{created, existing, skipped};
    }

    private int[] scanBurst(AlertRule rule, MetricQuery q, LocalDate start, LocalDate end) {
        int created = 0, existing = 0, skipped = 0;
        BigDecimal threshold = rule.getThreshold();
        for (ViewModels.FocusPoint fp : statisticsService.focusPoints(q, 50)) {
            if (fp.getNegativeCount() == null || threshold == null
                    || BigDecimal.valueOf(fp.getNegativeCount()).compareTo(threshold) < 0) {
                continue;
            }
            ViewModels.RankItem item = ViewModels.RankItem.builder()
                    .name(fp.getTagName()).code(fp.getTagName())
                    .total(fp.getTotal()).badCount(fp.getNegativeCount())
                    .build();
            int r = upsert(rule, item, "差评扎堆条数", fp.getNegativeCount().doubleValue(), start, end,
                    String.format("标签「%s」在 %s 至 %s 出现 %d 条负向评价。",
                            fp.getTagName(), start, end, fp.getNegativeCount()));
            if (r == 1) created++; else existing++;
        }
        return new int[]{created, existing, skipped};
    }

    private List<ViewModels.RankItem> resolveTargets(AlertRule rule, MetricQuery q) {
        List<ViewModels.RankItem> items = statisticsService.skuRanking(q, 200);
        if (rule.getTargetId() != null && StringUtils.hasText(rule.getTargetName())) {
            return items.stream().filter(i -> rule.getTargetName().equals(i.getName())
                    || rule.getTargetName().equals(i.getCode())).toList();
        }
        return items;
    }

    /**
     * 以 ruleId + 维度 + 目标 + 窗口 去重。返回 1 表示新建，0 表示已存在。
     */
    private int upsert(AlertRule rule, ViewModels.RankItem item, String metric,
                       Double displayValue, LocalDate start, LocalDate end, String message) {
        String dimension = rule.getDimension() == null ? "SKU" : rule.getDimension();
        String target = item.getName();
        return alertRecordRepository
                .findByRuleIdAndDimensionAndTargetNameAndWindowStartAndWindowEnd(
                        rule.getId(), dimension, target, start, end)
                .map(existing -> 0)
                .orElseGet(() -> {
                    AlertRecord record = new AlertRecord();
                    record.setRuleId(rule.getId());
                    record.setRuleName(rule.getName());
                    record.setDimension(dimension);
                    record.setTargetName(target);
                    record.setMetricName(metric);
                    record.setMetricValue(displayValue);
                    record.setThreshold(rule.getThreshold() == null ? null : rule.getThreshold().doubleValue());
                    record.setLevel(rule.getLevel() == null ? "MEDIUM" : rule.getLevel());
                    record.setMessage(message);
                    record.setStatus("NEW");
                    record.setCreatedAt(LocalDateTime.now(BeautyDemoImportService.SHANGHAI));
                    record.setAlertType("REPUTATION");
                    record.setWindowStart(start);
                    record.setWindowEnd(end);
                    record.setFactSnapshot(snapshot(item, metric, displayValue, rule, start, end));
                    record.setRuleSnapshot("规则=" + rule.getName()
                            + "；类型=" + rule.getRuleType()
                            + "；阈值=" + rule.getThreshold()
                            + "；minSample=" + rule.getMinSample()
                            + "；窗口=" + rule.getWindowDays() + "天");
                    alertRecordRepository.save(record);
                    return 1;
                });
    }

    private String snapshot(ViewModels.RankItem item, String metric, Double value,
                            AlertRule rule, LocalDate start, LocalDate end) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("product", item.getName());
        map.put("goodCount", item.getGoodCount());
        map.put("midCount", item.getMidCount());
        map.put("badCount", item.getBadCount());
        map.put("total", item.getTotal());
        map.put("metric", metric);
        map.put("metricValue", value);
        map.put("threshold", rule.getThreshold());
        map.put("minSample", rule.getMinSample());
        map.put("windowStart", start);
        map.put("windowEnd", end);
        map.put("datasetKey", com.xiaomi.eagle.search.es.DatasetScope.configured());
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            return map.toString();
        }
    }

    private ViewModels.DatasetView safeDataset() {
        try {
            return datasetService.current();
        } catch (Exception e) {
            return null;
        }
    }

    private long nz(Long v) {
        return v == null ? 0 : v;
    }

    private ViewModels.AlertRuleView toRuleView(AlertRule r) {
        return ViewModels.AlertRuleView.builder()
                .id(r.getId()).name(r.getName()).ruleType(r.getRuleType())
                .threshold(r.getThreshold() == null ? null : r.getThreshold().doubleValue())
                .windowDays(r.getWindowDays()).minSample(r.getMinSample())
                .dimension(r.getDimension()).targetId(r.getTargetId())
                .targetName(r.getTargetName()).level(r.getLevel()).notifyChannel(r.getNotifyChannel())
                .cooldownMinutes(r.getCooldownMinutes()).enabled(r.getEnabled()).description(r.getDescription())
                .build();
    }

    private ViewModels.AlertRecordView toRecordView(AlertRecord r) {
        return ViewModels.AlertRecordView.builder()
                .id(r.getId()).ruleId(r.getRuleId()).ruleName(r.getRuleName()).dimension(r.getDimension())
                .targetName(r.getTargetName()).metricName(r.getMetricName()).metricValue(r.getMetricValue())
                .threshold(r.getThreshold()).level(r.getLevel()).message(r.getMessage()).status(r.getStatus())
                .createdAt(r.getCreatedAt()).handledAt(r.getHandledAt()).handledBy(r.getHandledBy())
                .handleNote(r.getHandleNote()).owner(r.getOwner())
                .factSnapshot(r.getFactSnapshot()).ruleSnapshot(r.getRuleSnapshot())
                .windowStart(r.getWindowStart()).windowEnd(r.getWindowEnd())
                .alertType(r.getAlertType()).version(r.getVersion())
                .build();
    }
}
