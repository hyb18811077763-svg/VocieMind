-- 第五层（5B）：官方结果「投影 + 对账」的 DDL 与 ES 索引引导
-- 可重复执行：只 CREATE TABLE IF NOT EXISTS；ES 部分只在索引不存在时创建。
--
-- 两张"数据结构"分开管：
--   1) 关系库：official_index_reconcile —— 对账巡检与人工补偿的审计（谁、何时、为什么、复验结果）
--   2) ES：月度物理索引 + 读别名 —— 官方通道专用 mapping v2（新增字段，dynamic:strict）
-- 为什么审计必须落库：对账的价值在"事后可证明"，只打日志等于没有（见 OfficialReconcileAuditStore 注释）。

CREATE TABLE IF NOT EXISTS official_index_reconcile (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  dataset_key    VARCHAR(128)  NULL COMMENT 'ds:<industry>:official；补偿接口可能为空',
  official_key   VARCHAR(256)  NULL COMMENT 'Mongo official_nlp_docs._id',
  es_doc_id      BIGINT        NULL COMMENT 'ES _id = fact_comment.id',
  category       VARCHAR(48)   NULL COMMENT 'MISSING_DOC/VERSION_LAG/SAME_VERSION_DIFF_CONTENT/ES_AHEAD/ORPHAN/CROSS_MONTH_DUPLICATE',
  mongo_task_id  VARCHAR(64)   NULL COMMENT '发现时的 syncTask.taskId（补偿的 CAS 前提）',
  mongo_version  BIGINT        NULL,
  es_version     BIGINT        NULL,
  action         VARCHAR(32)   NOT NULL COMMENT 'SCAN 巡检 / REQUEUE 重登 / SKIP 跳过 / NOOP 幂等命中',
  operator       VARCHAR(128)  NULL COMMENT 'X-Operator，system:reconcile 表示自动',
  reason         VARCHAR(512)  NULL COMMENT '人工补偿必填',
  result         VARCHAR(64)   NULL COMMENT 'OK/FOUND/REQUEUED/CAS_MISMATCH/SKIPPED/ERROR',
  detail         VARCHAR(1024) NULL COMMENT '分类依据 + 重登后复验的 state',
  created_at     DATETIME      NOT NULL,
  KEY idx_official_reconcile_key (official_key),
  KEY idx_official_reconcile_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='官方索引对账与补偿审计';

-- ---------------------------------------------------------------------------
-- ES 引导（本脚本不在应用启动时执行，只作为上线步骤；应用侧也会按需自动建索引）
--
-- 读别名统一指向全部月度索引；写入永远写具体月度索引，路由可预测：
--   eagle-mvp-reviews-official-v2-sandbox-yyyyMM  ← 默认（官方数据落隔离测试索引）
--   eagle-mvp-reviews-official-v2-yyyyMM          ← 正式（显式关闭 sandbox 后才用）
--   eagle-mvp-reviews-official-v2[-sandbox]       ← 读别名
--
--   curl -XPUT "$ES/eagle-mvp-reviews-official-v2-sandbox-202611" -H 'Content-Type: application/json' -d @mapping.json
--   curl -XPOST "$ES/_aliases" -H 'Content-Type: application/json' -d '{
--     "actions":[{"add":{"index":"eagle-mvp-reviews-official-v2-sandbox-202611",
--                        "alias":"eagle-mvp-reviews-official-v2-sandbox"}}]}'
--
-- mapping 由 OfficialEsIndexContract 生成（26 个 v1 字段 + officialKey/docKind/resultVersion/
-- ingestBatchId/contentDigest，dynamic=strict，_meta.schemaVersion=2）。
-- 注意：已存在的 v1 索引的 dynamic:strict 不会被常量修改改变 —— 这就是必须新建 v2 索引的原因，
-- 绝不能往旧索引里写官方文档（缺字段必然 400，且会污染旧链路的读路径）。
