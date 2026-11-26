package com.xiaomi.eagle.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 快照：把「这一刻的数据」冻结成一份 JSON，重试与发布都只读这一份。
 *
 * <p>同一执行（runId）只允许一份快照，重复调用直接复用，避免重试时又取一次数、
 * 拿到被重灌过的数据，最后报告里的数字和结论互相打架。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportSnapshotService {

    private final ReportSnapshotRepository repository;
    private final ReportProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * 快照里的范围优先级：metrics 带的 {@code scope}（L6 从实际 {@code QueryContext} 生成）> 就绪凭据 > 任务范围。
     *
     * <p>只认「真正过滤过的范围」，不和任务声明混着拼：任务说 SKU 7002、取数却按全盘过滤时，
     * 报告上必须写全盘（并让下游看到 scope 与 scopeKey 不一致），而不是写一个和数字无关的标题。
     */
    static ReportModels.Readiness.Scope scopeOf(ReportJob job, ReportModels.Readiness readiness,
                                                Map<String, Object> metrics) {
        ReportModels.Readiness.Scope base = ReportScopeBlocks.of(job, readiness);
        Map<String, Object> declared = metrics == null ? Map.of() : asMap(metrics.get("scope"));
        if (declared.isEmpty()) {
            return base;
        }
        String datasetKey = str(declared.get("datasetKey"));
        String sku = str(declared.get("sku"));
        String platform = str(declared.get("platform"));
        java.time.LocalDate from = date(declared.get("from"));
        java.time.LocalDate to = date(declared.get("to"));
        return ReportScopeBlocks.of(
                datasetKey == null ? base.datasetKey() : datasetKey,
                sku == null ? base.sku() : sku,
                platform == null ? base.platform() : platform,
                from == null ? base.from() : from,
                to == null ? base.to() : to,
                base.revision() == null ? str(declared.get("revision")) : base.revision());
    }

    private static String str(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    private static java.time.LocalDate date(Object value) {
        String text = str(value);
        if (text == null) {
            return null;
        }
        try {
            return java.time.LocalDate.parse(text.length() > 10 ? text.substring(0, 10) : text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @Transactional
    public ReportSnapshot createOrGet(ReportJob job, String runId, Map<String, Object> metrics,
                                      ReportModels.Readiness readiness) {
        return repository.findByRunId(runId).orElseGet(() -> {
            String snapshotId = UUID.randomUUID().toString();
            /*
             * 范围块在这里落一次，正文与 PDF 都从这个 payload 读——
             * 以前标题、详情、正文各拼各的，真机上出现「标题全盘、详情 SKU 7002、range 是 {}」。
             */
            ReportModels.Readiness.Scope scope = scopeOf(job, readiness, metrics);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("snapshotId", snapshotId);
            payload.put("jobId", job.getId());
            payload.put("runId", runId);
            payload.put("reportType", job.getReportType());
            payload.put("bizDate", job.getBizDate().toString());
            payload.put("scopeKey", job.getScopeKey());
            payload.put("dataVersion", readiness.dataVersion());
            String credentialNote = null;
            Map<String, String> coveredWindows = Map.of();
            if (readiness.credential() != null) {
                // 凭据进快照：历史版本能回答「这份日报当时按哪个窗口、哪个水位出的」
                ReportModels.Readiness.Credential c = readiness.credential();
                Map<String, Object> credential = new LinkedHashMap<>();
                credential.put("datasetKey", c.datasetKey());
                credential.put("bizDate", String.valueOf(c.bizDate()));
                credential.put("windowStart", String.valueOf(c.windowStart()));
                credential.put("windowEndExclusive", String.valueOf(c.windowEndExclusive()));
                credential.put("watermark", c.watermark() == null ? null : c.watermark().toString());
                credential.put("processingFinished", c.processingFinished());
                credential.put("dataCount", c.dataCount());
                credential.put("dataStart", String.valueOf(c.dataStart()));
                credential.put("dataEnd", String.valueOf(c.dataEnd()));
                credential.put("coveredWindows", c.coveredWindows());
                credential.put("revision", scope.revision());
                credential.put("scopeKey", scope.key());
                payload.put("credential", credential);
                if (c.coveredWindows() != null) {
                    coveredWindows = c.coveredWindows();
                }
                credentialNote = "watermark=" + c.watermark() + ",dataCount=" + c.dataCount()
                        + ",processingFinished=" + c.processingFinished();
            }
            payload.put("metricVersion", properties.getMetricVersion());
            payload.put("zeroComments", readiness.zeroComments());
            payload.put("dataNote", readiness.note());
            payload.putAll(metrics);
            /*
             * 范围三件套放在 putAll 之后：它们是这一份快照的「唯一口径」，
             * 由 scopeOf 决定，任何 metrics 里的同名键都不能把它们覆盖成另一种说法。
             */
            payload.put("scope", ReportScopeBlocks.scopeMap(scope));
            payload.put("range", ReportScopeBlocks.rangeMap(scope));
            payload.put("scopeDetail", ReportScopeBlocks.detailMap(scope, job, java.util.List.of(),
                    coveredWindows, readiness.dataVersion(), credentialNote));

            ReportSnapshot snapshot = new ReportSnapshot();
            snapshot.setSnapshotId(snapshotId);
            snapshot.setJobId(job.getId());
            snapshot.setRunId(runId);
            snapshot.setBizDate(job.getBizDate());
            snapshot.setScopeKey(job.getScopeKey());
            snapshot.setDataVersion(readiness.dataVersion());
            snapshot.setMetricVersion(properties.getMetricVersion());
            try {
                snapshot.setPayload(objectMapper.writeValueAsString(payload));
            } catch (Exception e) {
                throw new IllegalStateException("快照序列化失败", e);
            }
            return repository.save(snapshot);
        });
    }

    public Map<String, Object> read(ReportSnapshot snapshot) {
        try {
            return objectMapper.readValue(snapshot.getPayload(), new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("快照反序列化失败：" + snapshot.getSnapshotId(), e);
        }
    }

    /** 证据集合：校验阶段用它判断「引用的评论是否真的在本轮数据里」。 */
    @SuppressWarnings("unchecked")
    public java.util.Set<Long> evidenceIds(Map<String, Object> payload) {
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        Object raw = payload.get("evidence");
        if (raw instanceof Iterable<?> rows) {
            for (Object row : rows) {
                if (row instanceof Map<?, ?> map && map.get("id") instanceof Number number) {
                    ids.add(number.longValue());
                }
            }
        }
        return ids;
    }
}
