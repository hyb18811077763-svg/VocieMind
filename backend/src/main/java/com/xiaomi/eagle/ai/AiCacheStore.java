package com.xiaomi.eagle.ai;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.xiaomi.eagle.entity.AiExplainCache;
import com.xiaomi.eagle.entity.AiQaCache;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.entity.AiReportCache;
import com.xiaomi.eagle.repository.AiExplainCacheRepository;
import com.xiaomi.eagle.repository.AiQaCacheRepository;
import com.xiaomi.eagle.repository.AiReportCacheRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * AI 结果缓存（H2）读写。缓存只存已经算好的完整响应，GET 时不会触发模型或 scan。
 *
 * <p>序列化使用独立 ObjectMapper：全局 ObjectMapper 会把 Long 写成字符串，
 * 这里要保留数字类型，前端才能继续按数字格式化。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiCacheStore {

    private final AiReportCacheRepository reportRepository;
    private final AiQaCacheRepository qaRepository;
    private final AiExplainCacheRepository explainRepository;
    private final AiProperties properties;
    private final BeautyDemoDatasetService datasetService;

    /** 今日研判的缓存类型：与旧 DAILY 分开，避免新结构污染 /ai 旧简报页。 */
    public static final String DAILY_INSIGHT = "DAILY_INSIGHT";

    /** 本地兜底版本：没有请求快照时（GET/兼容入口）用本地 promptVersion。 */
    @Deprecated
    public AiGenerationVersion currentVersion() {
        String dataset = datasetService.current().getDatasetVersion();
        return new AiGenerationVersion(properties.getEngineVersion(), properties.getPromptVersion(), dataset);
    }

    /**
     * 请求级版本：promptVersion 一律用本请求 effectiveConfigVersion，
     * 保证「查缓存用的版本」与「写运行记录的版本」是同一个值。
     */
    public AiGenerationVersion currentVersion(AiConfigSnapshot snapshot) {
        if (snapshot == null) {
            return currentVersion();
        }
        String dataset = datasetService.current().getDatasetVersion();
        return new AiGenerationVersion(properties.getEngineVersion(),
                snapshot.effectiveConfigVersion(), dataset);
    }

    private boolean sameVersion(AiGenerationVersion current, String engine, String prompt, String dataset) {
        return current != null && current.matches(engine, prompt, dataset);
    }

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    // ------------------------------------------------------------------ 报告

    public Optional<AiDemoModels.ReportResponse> readReport(String type, LocalDate date) {
        return reportRepository.findByReportTypeAndCacheDate(type, date)
                .flatMap(row -> read(row.getPayload(), AiDemoModels.ReportResponse.class)
                        .map(payload -> {
                            payload.setCached(true);
                            if (payload.getGeneratedAt() == null) {
                                payload.setGeneratedAt(row.getGeneratedAt());
                            }
                            return payload;
                        }));
    }

    /** POST refresh=false 用：只有三版本完全一致才复用，旧行（null 版本）一律视为不匹配。 */
    public Optional<AiDemoModels.ReportResponse> readReportReusable(String type, LocalDate date,
                                                                    AiGenerationVersion version) {
        return reportRepository.findByReportTypeAndCacheDate(type, date)
                .filter(row -> sameVersion(version, row.getEngineVersion(), row.getPromptVersion(),
                        row.getDatasetVersion()))
                .flatMap(row -> readReport(type, date));
    }

    @Deprecated
    public Optional<AiDemoModels.ReportResponse> readReportReusable(String type, LocalDate date) {
        return readReportReusable(type, date, currentVersion());
    }

    public void saveReport(String type, LocalDate date, AiDemoModels.ReportResponse payload,
                           AiGenerationVersion version) {
        try {
            LocalDateTime now = LocalDateTime.now();
            if (payload.getGeneratedAt() == null) {
                payload.setGeneratedAt(now);
            }
            payload.setCached(false);
            AiReportCache row = reportRepository.findByReportTypeAndCacheDate(type, date)
                    .orElseGet(AiReportCache::new);
            row.setReportType(type);
            row.setCacheDate(date);
            row.setPayload(mapper.writeValueAsString(payload));
            row.setStatus(payload.getStatus() == null ? "OK" : payload.getStatus());
            row.setGeneratedAt(payload.getGeneratedAt());
            row.setUpdatedAt(now);
            AiGenerationVersion v = version == null ? currentVersion() : version;
            row.setEngineVersion(v.engineVersion());
            row.setPromptVersion(v.promptVersion());
            row.setDatasetVersion(v.datasetVersion());
            reportRepository.save(row);
        } catch (Exception e) {
            // 缓存写失败不能影响本次响应：页面仍能展示刚生成的结果
            log.warn("ai.cache.report write failed type={} date={} reason={}", type, date, e.toString());
        }
    }

    @Deprecated
    public void saveReport(String type, LocalDate date, AiDemoModels.ReportResponse payload) {
        saveReport(type, date, payload, currentVersion());
    }

    // ------------------------------------------------------------------ 今日研判 / AI 解读

    /**
     * 已生成日报 / 周报的日期（研判中心历史列表）。只读缓存，不生成、不 scan、不打模型。
     * 与 DAILY_INSIGHT 分开：两种结构不能混进同一份历史列表。
     */
    public java.util.List<LocalDate> reportDates(String type) {
        String key = type == null ? "" : type.trim().toUpperCase();
        if (!"DAILY".equals(key) && !"WEEKLY".equals(key)) {
            return java.util.List.of();
        }
        return reportRepository.findByReportTypeOrderByCacheDateDesc(key).stream()
                .map(AiReportCache::getCacheDate)
                .toList();
    }

    /** 已生成研判的日期（研判中心历史列表）；只读缓存。 */
    public java.util.List<LocalDate> dailyInsightDates() {
        return reportRepository.findByReportTypeOrderByCacheDateDesc(DAILY_INSIGHT).stream()
                .map(AiReportCache::getCacheDate)
                .toList();
    }

    public Optional<AiDemoModels.DailyInsight> readDailyInsight(LocalDate date) {
        return reportRepository.findByReportTypeAndCacheDate(DAILY_INSIGHT, date)
                .flatMap(row -> read(row.getPayload(), AiDemoModels.DailyInsight.class)
                        .map(payload -> {
                            payload.setCached(true);
                            if (payload.getGeneratedAt() == null) {
                                payload.setGeneratedAt(row.getGeneratedAt());
                            }
                            return payload;
                        }));
    }

    public Optional<AiDemoModels.DailyInsight> readDailyInsightReusable(LocalDate date,
                                                                        AiGenerationVersion version) {
        return reportRepository.findByReportTypeAndCacheDate(DAILY_INSIGHT, date)
                .filter(row -> sameVersion(version, row.getEngineVersion(), row.getPromptVersion(),
                        row.getDatasetVersion()))
                .flatMap(row -> readDailyInsight(date));
    }

    @Deprecated
    public Optional<AiDemoModels.DailyInsight> readDailyInsightReusable(LocalDate date) {
        return readDailyInsightReusable(date, currentVersion());
    }

    public void saveDailyInsight(LocalDate date, AiDemoModels.DailyInsight payload,
                                 AiGenerationVersion version) {
        try {
            LocalDateTime now = LocalDateTime.now();
            if (payload.getGeneratedAt() == null) {
                payload.setGeneratedAt(now);
            }
            payload.setCached(false);
            AiReportCache row = reportRepository.findByReportTypeAndCacheDate(DAILY_INSIGHT, date)
                    .orElseGet(AiReportCache::new);
            row.setReportType(DAILY_INSIGHT);
            row.setCacheDate(date);
            row.setPayload(mapper.writeValueAsString(payload));
            row.setStatus(payload.getStatus() == null ? "OK" : payload.getStatus());
            row.setGeneratedAt(payload.getGeneratedAt());
            row.setUpdatedAt(now);
            AiGenerationVersion v = version == null ? currentVersion() : version;
            row.setEngineVersion(v.engineVersion());
            row.setPromptVersion(v.promptVersion());
            row.setDatasetVersion(v.datasetVersion());
            reportRepository.save(row);
        } catch (Exception e) {
            // 与旧报告一致：写缓存失败也要把本次生成结果返回给页面
            log.warn("ai.cache.insight write failed date={} reason={}", date, e.toString());
        }
    }

    @Deprecated
    public void saveDailyInsight(LocalDate date, AiDemoModels.DailyInsight payload) {
        saveDailyInsight(date, payload, currentVersion());
    }

    public Optional<AiDemoModels.ExplainResponse> readExplain(String targetType, String targetKey,
                                                              LocalDate date, String chartKey) {
        String key = chartKey == null ? "" : chartKey;
        return explainRepository.findByTargetTypeAndTargetKeyAndCacheDateAndChartKey(targetType, targetKey, date, key)
                .flatMap(row -> read(row.getPayload(), AiDemoModels.ExplainResponse.class)
                        .map(payload -> {
                            payload.setCached(true);
                            if (payload.getGeneratedAt() == null) {
                                payload.setGeneratedAt(row.getGeneratedAt());
                            }
                            return payload;
                        }));
    }

    public Optional<AiDemoModels.ExplainResponse> readExplainReusable(String targetType, String targetKey,
                                                                     LocalDate date, String chartKey,
                                                                     AiGenerationVersion version) {
        return explainRepository.findByTargetTypeAndTargetKeyAndCacheDateAndChartKey(targetType, targetKey,
                        date, chartKey)
                .filter(row -> sameVersion(version, row.getEngineVersion(), row.getPromptVersion(),
                        row.getDatasetVersion()))
                .flatMap(row -> readExplain(targetType, targetKey, date, chartKey));
    }

    @Deprecated
    public Optional<AiDemoModels.ExplainResponse> readExplainReusable(String targetType, String targetKey,
                                                                     LocalDate date, String chartKey) {
        return readExplainReusable(targetType, targetKey, date, chartKey, currentVersion());
    }

    public Optional<AiDemoModels.QaResponse> readQaReusable(String questionId, LocalDate date,
                                                            AiGenerationVersion version) {
        return qaRepository.findByQuestionIdAndCacheDate(questionId, date)
                .filter(row -> sameVersion(version, row.getEngineVersion(), row.getPromptVersion(),
                        row.getDatasetVersion()))
                .flatMap(row -> readQa(questionId, date));
    }

    @Deprecated
    public Optional<AiDemoModels.QaResponse> readQaReusable(String questionId, LocalDate date) {
        return readQaReusable(questionId, date, currentVersion());
    }

    public void saveExplain(String targetType, String targetKey, LocalDate date, String chartKey,
                            AiDemoModels.ExplainResponse payload, AiGenerationVersion version) {
        try {
            LocalDateTime now = LocalDateTime.now();
            if (payload.getGeneratedAt() == null) {
                payload.setGeneratedAt(now);
            }
            payload.setCached(false);
            String key = chartKey == null ? "" : chartKey;
            AiExplainCache row = explainRepository
                    .findByTargetTypeAndTargetKeyAndCacheDateAndChartKey(targetType, targetKey, date, key)
                    .orElseGet(AiExplainCache::new);
            row.setTargetType(targetType);
            row.setTargetKey(targetKey);
            row.setCacheDate(date);
            row.setChartKey(key);
            row.setPayload(mapper.writeValueAsString(payload));
            row.setStatus(payload.getStatus() == null ? "OK" : payload.getStatus());
            row.setGeneratedAt(payload.getGeneratedAt());
            row.setUpdatedAt(now);
            AiGenerationVersion v = version == null ? currentVersion() : version;
            row.setEngineVersion(v.engineVersion());
            row.setPromptVersion(v.promptVersion());
            row.setDatasetVersion(v.datasetVersion());
            explainRepository.save(row);
        } catch (Exception e) {
            log.warn("ai.cache.explain write failed type={} key={} date={} reason={}",
                    targetType, targetKey, date, e.toString());
        }
    }

    @Deprecated
    public void saveExplain(String targetType, String targetKey, LocalDate date, String chartKey,
                            AiDemoModels.ExplainResponse payload) {
        saveExplain(targetType, targetKey, date, chartKey, payload, currentVersion());
    }

    // ------------------------------------------------------------------ 问答

    public Optional<AiDemoModels.QaResponse> readQa(String questionId, LocalDate date) {
        return qaRepository.findByQuestionIdAndCacheDate(questionId, date)
                .flatMap(row -> read(row.getPayload(), AiDemoModels.QaResponse.class)
                        .map(payload -> {
                            payload.setCached(true);
                            if (payload.getGeneratedAt() == null) {
                                payload.setGeneratedAt(row.getGeneratedAt());
                            }
                            return payload;
                        }));
    }

    public void saveQa(String questionId, LocalDate date, AiDemoModels.QaResponse payload,
                       AiGenerationVersion version) {
        try {
            LocalDateTime now = LocalDateTime.now();
            if (payload.getGeneratedAt() == null) {
                payload.setGeneratedAt(now);
            }
            payload.setCached(false);
            AiQaCache row = qaRepository.findByQuestionIdAndCacheDate(questionId, date)
                    .orElseGet(AiQaCache::new);
            row.setQuestionId(questionId);
            row.setCacheDate(date);
            row.setPayload(mapper.writeValueAsString(payload));
            row.setStatus(payload.getStatus() == null ? "OK" : payload.getStatus());
            row.setGeneratedAt(payload.getGeneratedAt());
            row.setUpdatedAt(now);
            AiGenerationVersion v = version == null ? currentVersion() : version;
            row.setEngineVersion(v.engineVersion());
            row.setPromptVersion(v.promptVersion());
            row.setDatasetVersion(v.datasetVersion());
            qaRepository.save(row);
        } catch (Exception e) {
            log.warn("ai.cache.qa write failed question={} date={} reason={}", questionId, date, e.toString());
        }
    }

    @Deprecated
    public void saveQa(String questionId, LocalDate date, AiDemoModels.QaResponse payload) {
        saveQa(questionId, date, payload, currentVersion());
    }

    private <T> Optional<T> read(String payload, Class<T> type) {
        if (payload == null || payload.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(mapper.readValue(payload, type));
        } catch (Exception e) {
            log.warn("ai.cache read failed type={} reason={}", type.getSimpleName(), e.toString());
            return Optional.empty();
        }
    }
}
