-- VoiceMind V2.1 双实例滚动重启：执行者与租约
-- 1) 先上线可兼容表结构（旧应用不依赖新列）；
-- 2) 待所有副本升级到理解租约的版本后，再启用新恢复策略；
-- 3) 回退保留兼容列，不要删列。
-- 执行：mysql -h127.0.0.1 -P13306 -uroot -p voicemind_v3 < db/ai-v2-lease-20261209.sql

ALTER TABLE ai_v2_request
    ADD COLUMN worker_id VARCHAR(64) NULL COMMENT '执行者进程身份（每次启动生成）',
    ADD COLUMN lease_expires_at DATETIME(6) NULL COMMENT '执行租约到期时间（数据库时钟）';

CREATE INDEX idx_ai_v2_status_lease
    ON ai_v2_request (status, lease_expires_at);

-- 历史无租约 RUNNING 不在自动回收范围：先确认原执行者已退出，再按批次人工终结。
-- 示例（确认后执行）：
-- UPDATE ai_v2_request
--    SET status='FAILED', error_code='INTERRUPTED', reason='迁移前无租约 RUNNING，人工对账终结',
--        finished_at=NOW(6)
--  WHERE status='RUNNING' AND lease_expires_at IS NULL;
