-- 第五层（5A）：官方 NLP 正式结果「接收 + 落库 + 批次登记」
-- 可重复执行：只 CREATE TABLE IF NOT EXISTS，不删表、不改存量列。
-- 为什么必须有这份 DDL：application-mysql.yml 是 ddl-auto=validate，
-- 本地 H2 用 update 能自动建表，生产少了脚本就会启动即失败（前四层 review_index_* 的教训）。
--
-- 三张表职责：
--   official_nlp_ingest_batch  接收台账（幂等键 ingest_batch_id + 请求摘要）
--   official_nlp_ingest_item   批次成员（稳定 event_id 幂等补登，重投不产生重复行）
--   official_nlp_change_audit  关键变更审计（OK / STALE / CONFLICT，不记幂等重投）

CREATE TABLE IF NOT EXISTS official_nlp_ingest_batch (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  ingest_batch_id VARCHAR(96)  NOT NULL COMMENT '上游批次号，open-api 幂等键',
  dataset_key    VARCHAR(64)  NOT NULL COMMENT '固定 ds:<industry>:official',
  source         VARCHAR(40)  NULL,
  gov_version    INT          NULL,
  result_version INT          NULL COMMENT '本批结论版本，同版本不同内容判 CONFLICT',
  total          INT          NOT NULL DEFAULT 0,
  accepted       INT          NOT NULL DEFAULT 0 COMMENT '本次真正写入 Mongo 的条数',
  updated        INT          NOT NULL DEFAULT 0 COMMENT 'accepted 中覆盖旧版本的条数',
  duplicated     INT          NOT NULL DEFAULT 0 COMMENT '幂等命中条数（重投）',
  stale          INT          NOT NULL DEFAULT 0 COMMENT '版本小于已存，未覆盖',
  conflicted     INT          NOT NULL DEFAULT 0 COMMENT '同版本不同内容，拒绝覆盖',
  rejected       INT          NOT NULL DEFAULT 0 COMMENT '非法条目（未落库）',
  state          VARCHAR(16)  NOT NULL DEFAULT 'RECEIVED' COMMENT 'RECEIVED / DONE / PARTIAL',
  request_hash   VARCHAR(64)  NULL COMMENT 'sha256(规范化请求)：同批次号换内容必须 409',
  resumes        INT          NOT NULL DEFAULT 0 COMMENT '补偿重投次数（续做），用于告警',
  message        VARCHAR(500) NULL,
  received_at    DATETIME     NOT NULL,
  finished_at    DATETIME     NULL,
  UNIQUE KEY uk_official_ingest (ingest_batch_id),
  KEY idx_official_ingest_ds (dataset_key, received_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='官方 NLP 结果接收台账';

CREATE TABLE IF NOT EXISTS official_nlp_ingest_item (
  id               BIGINT AUTO_INCREMENT PRIMARY KEY,
  ingest_batch_id  VARCHAR(96)  NOT NULL,
  event_id         VARCHAR(64)  NOT NULL COMMENT '稳定事件 ID：sha256(officialKey|resultVersion|payloadHash)',
  official_key     VARCHAR(200) NULL COMMENT 'Mongo _id，不含版本',
  task_id          VARCHAR(240) NULL COMMENT 'officialKey:v<resultVersion>',
  source           VARCHAR(40)  NULL,
  source_comment_id VARCHAR(120) NULL,
  result_version   INT          NULL,
  payload_hash     VARCHAR(64)  NULL COMMENT '规范化内容摘要',
  outcome          VARCHAR(16)  NOT NULL COMMENT 'OK / IDEMPOTENT / STALE / CONFLICT / INVALID',
  reason           VARCHAR(300) NULL,
  written          INT          NOT NULL DEFAULT 0 COMMENT '1=本次写了 Mongo，0=未写',
  index_no         INT          NOT NULL DEFAULT 0 COMMENT '请求内序号，保证明细可对照',
  created_at       DATETIME     NOT NULL,
  UNIQUE KEY uk_official_item (ingest_batch_id, event_id),
  KEY idx_official_item_key (official_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='官方 NLP 批次成员：稳定事件 ID 保证补登不重复';

CREATE TABLE IF NOT EXISTS official_nlp_change_audit (
  id               BIGINT AUTO_INCREMENT PRIMARY KEY,
  official_key     VARCHAR(200) NOT NULL,
  task_id          VARCHAR(240) NULL,
  dataset_key      VARCHAR(64)  NULL,
  ingest_batch_id  VARCHAR(96)  NULL,
  event_id         VARCHAR(64)  NULL,
  source_comment_id VARCHAR(120) NULL,
  from_version     INT          NULL COMMENT '变更前的 resultVersion（新建时为空）',
  to_version       INT          NULL,
  outcome          VARCHAR(16)  NOT NULL COMMENT 'OK / STALE / CONFLICT',
  changed_fields   VARCHAR(400) NULL COMMENT 'content,sku,sentiment,...',
  created_at       DATETIME     NOT NULL,
  KEY idx_official_audit_key (official_key, id),
  KEY idx_official_audit_batch (ingest_batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='官方 NLP 关键变更审计';
