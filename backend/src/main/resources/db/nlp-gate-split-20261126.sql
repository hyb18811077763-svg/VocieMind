-- 门禁拆分（情感 / 标签两个独立结论）所需的列。
-- 现有库执行一次即可；Hibernate ddl-auto=update 也会自动补这三列（演示环境启动脚本用的就是 update）。
-- 不删列、不改存量：历史行的三个新列保持 NULL，表示「旧逻辑未记录」，不冒充已确认结论。
ALTER TABLE nlp_task
  ADD COLUMN gate_sentiment VARCHAR(24) NULL
    COMMENT '情感结论：CONFIRMED_NEGATIVE/CONFIRMED_NEUTRAL/SENTIMENT_UNCERTAIN/TECHNICAL_FAILURE' AFTER gate_reason,
  ADD COLUMN gate_tag VARCHAR(24) NULL
    COMMENT '标签结论：TAGGED/NO_TAG_CONFIRMED/TAG_UNCERTAIN/TECHNICAL_FAILURE' AFTER gate_sentiment,
  ADD COLUMN gate_threshold DOUBLE NULL
    COMMENT '本次判定实际使用的置信度阈值，与原因分开留痕' AFTER gate_tag;

-- 观察用：WAITING_BAIDU 的 20 条恢复前先看清楚是哪一批（只读，不改数据）
-- select status, gov_version, count(*) from nlp_task where status = 'WAITING_BAIDU' group by status, gov_version;
