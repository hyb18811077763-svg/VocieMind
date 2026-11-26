-- =============================================================================
-- L7 报告交付：独立 PDF 文件任务表（MySQL 8，幂等）
--
-- 为什么单独一张表：PDF 生成是「可重试、可观测、与报告发布解耦」的独立作业。
-- 发布事务只负责种下 PENDING 行（与 PUBLISHED 同事务提交），渲染/上传由文件任务
-- 按租约领取，失败可重试，绝不影响在线正文。
--
-- 唯一键 (report_version_id, file_type)：一个版本一份 PDF，重复种任务只复用不新建；
-- execution_token：执行栅栏，旧执行者迟到返回时条件更新 0 行，不能覆盖已 READY 的对象。
-- =============================================================================
CREATE TABLE IF NOT EXISTS `report_file` (
  `id`                   BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `report_version_id`    BIGINT       NOT NULL COMMENT 'report_version.id，只对 PUBLISHED 版本建任务',
  `file_type`            VARCHAR(16)  NOT NULL DEFAULT 'PDF' COMMENT 'PDF（预留 XLSX/DOCX）',
  `template_version`     VARCHAR(32)  NOT NULL DEFAULT 'report-pdf-v1' COMMENT '固定模板版本，进 PDF 元信息',
  `state`                VARCHAR(16)  NOT NULL DEFAULT 'PENDING'
                         COMMENT 'PENDING/RUNNING/READY/FAILED/RETRY_WAIT',
  `attempts`             INT          NOT NULL DEFAULT 0 COMMENT '已领取次数',
  `max_attempts`         INT          NOT NULL DEFAULT 5 COMMENT '渲染可重试上限',
  `lease_until`          DATETIME(3)  NULL COMMENT '租约到期；过期 RUNNING 可被重新领取',
  `execution_token`      VARCHAR(64)  NULL COMMENT '本次执行令牌，所有状态写入都以它为条件',
  `candidate_object_key` VARCHAR(512) NULL COMMENT '已上传候选对象键：断点恢复据此核验对象是否存在',
  `object_key`           VARCHAR(512) NULL COMMENT '已确认可读的对象键（READY 才写）',
  `size_bytes`           BIGINT       NULL COMMENT 'PDF 字节数',
  `sha256`               CHAR(64)     NULL COMMENT 'PDF 内容摘要，上传路径与完整性校验都用它',
  `page_count`           INT          NULL COMMENT '页数，渲染后校验 >= 1',
  `fail_reason`          VARCHAR(500) NULL COMMENT '最近一次失败原因（截断，给运维看）',
  `error_code`           VARCHAR(32)  NULL COMMENT 'RENDER_FAILED/OSS_UPLOAD_FAILED/OSS_NOT_CONFIGURED/VERSION_NOT_PUBLISHED',
  `next_attempt_at`      DATETIME(3)  NULL COMMENT 'RETRY_WAIT 的下次尝试时间（退避）',
  `operator`             VARCHAR(64)  NULL COMMENT '人工补偿操作者（X-Operator）',
  `reason`               VARCHAR(255) NULL COMMENT '人工补偿原因',
  `created_at`           DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`           DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_report_file_version_type` (`report_version_id`, `file_type`),
  KEY `idx_report_file_due` (`state`, `next_attempt_at`, `lease_until`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '报告文件生成任务（PDF）';
