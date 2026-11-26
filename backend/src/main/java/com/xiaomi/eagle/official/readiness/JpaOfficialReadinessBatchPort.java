package com.xiaomi.eagle.official.readiness;

import com.xiaomi.eagle.official.OfficialIngestBatch;
import com.xiaomi.eagle.official.OfficialIngestBatchRepository;
import com.xiaomi.eagle.official.OfficialIngestItemRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * MySQL 实现：取未 DONE 的批次及其已登记成员数。
 *
 * <p>为什么逐个批次数成员而不是一条 group by：就绪检查是低频运维接口（人工/发布前调用），
 * 未完成批次本来就应该是极少数；为它新增一条聚合 SQL 反而多一份要维护的映射。
 * 真出现上千个未完成批次时，那本身就是比"多几次 count"严重得多的问题。
 */
@Component
public class JpaOfficialReadinessBatchPort implements OfficialReadinessBatchPort {

    private static final String DONE = "DONE";

    private final OfficialIngestBatchRepository batches;
    private final OfficialIngestItemRepository items;

    public JpaOfficialReadinessBatchPort(OfficialIngestBatchRepository batches,
                                         OfficialIngestItemRepository items) {
        this.batches = batches;
        this.items = items;
    }

    @Override
    public List<BatchLag> openBatches(String datasetKey, int limit) {
        int max = Math.max(1, limit);
        List<OfficialIngestBatch> rows = batches.findByDatasetKeyAndStateNotOrderByIdAsc(datasetKey, DONE);
        List<BatchLag> out = new ArrayList<>();
        for (OfficialIngestBatch row : rows) {
            if (out.size() >= max) {
                break;
            }
            int total = row.getTotal();
            long registered = items.countByIngestBatchId(row.getIngestBatchId());
            out.add(new BatchLag(row.getIngestBatchId(), row.getState(), total, registered));
        }
        return out;
    }
}
