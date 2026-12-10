-- VoiceMind V2.1 会话滚动摘要（P1 上下文）
-- 原始消息仍在 ai_conversation_message；本表只保存已压缩历史与水位。
CREATE TABLE IF NOT EXISTS `ai_conversation_summary` (
  `conversation_id` VARCHAR(36) NOT NULL COMMENT '会话ID',
  `covered_message_id` VARCHAR(36) DEFAULT NULL COMMENT '摘要覆盖到的最后一条消息ID',
  `summary_text` LONGTEXT COMMENT '滚动摘要正文',
  `summary_version` BIGINT NOT NULL DEFAULT 1 COMMENT '版本条件写入用',
  `reviewed_messages` INT NOT NULL DEFAULT 0 COMMENT '已压缩消息数',
  `updated_at` DATETIME(6) NOT NULL COMMENT '最后更新时间',
  PRIMARY KEY (`conversation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI会话滚动摘要';
