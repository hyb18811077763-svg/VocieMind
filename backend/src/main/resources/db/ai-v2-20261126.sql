-- =============================================================================
-- VoiceMind AI v2 增量 DDL（2026-11-26，真机回归补丁）
--
-- 背景：ai_agent_run / ai_v2_request / ai_conversation / ai_conversation_message
-- 上的 JSON 正文列原为 TINYTEXT（上限 64KB）。真机跑真实报告与证据时，
-- answer_json（含 metrics/evidence/chartSeries）、tool_trace_json（工具轨迹）、
-- context_json（冻结的 QueryContext）、content_json（会话消息体）都会超过 64KB，
-- 表现是写库截断或直接报 "Data too long for column ..."：回答看似成功，落库却是坏 JSON。
--
-- 这里只做列扩容，全部幂等（MODIFY COLUMN ... LONGTEXT 可重复执行，
-- 长度由小改大不会丢数据；MySQL 5.7+/8.0 均适用）。
-- 幂等前提：这些列在建表时就允许 NULL（本仓库的实体均未声明 nullable=false）。
--
-- 执行：由 DBA/发布脚本执行，应用启动不自动改表。
--   mysql -h127.0.0.1 -P13306 -uroot -p voicemind_v3 < db/ai-v2-20261126.sql
--
-- 【与 db/20261126-schema-align.sql 的关系（执行顺序见后者文件头）】
--   本文件只覆盖 ai_* 四张表的 8 个列，是「AI v2 上线时的最小补丁」。
--   后续整库对齐用 db/20261126-schema-align.sql：它是本文件的超集，且同时修掉了实体侧
--   `@Lob` 在 Hibernate 6 + MySQL 上被渲染成 tinytext(255B)、导致 `ddl-auto=validate`
--   启动失败的问题（实体已统一改成 `@Column(columnDefinition = "LONGTEXT")`）。
--   两者对相同列写出的类型完全一致，重复执行不冲突；新环境直接跑 schema-align 即可，
--   老环境如果先跑过本文件，再跑 schema-align 也不会改变任何列的长度（只补注释/其余列）。
-- =============================================================================

-- 1) AI 执行记录：答案正文 + 工具轨迹（真实报告一次就是几百 KB）
ALTER TABLE ai_agent_run
    MODIFY COLUMN answer_json LONGTEXT COMMENT '最终答案 JSON（超 64KB 属正常）',
    MODIFY COLUMN tool_trace_json LONGTEXT COMMENT '工具调用轨迹 JSON';

-- 2) AI v2 请求：答案 / 冻结上下文 / 路由提示，问题本身也可能很长
ALTER TABLE ai_v2_request
    MODIFY COLUMN answer_json LONGTEXT COMMENT '回答 JSON（含 gate/trusted/conditionals）',
    MODIFY COLUMN context_json LONGTEXT COMMENT '冻结的 QueryContext JSON',
    MODIFY COLUMN route_hint_json LONGTEXT COMMENT '路由提示 JSON',
    MODIFY COLUMN question TEXT COMMENT '用户问题（可含长文本/多行）';

-- 3) 会话：多轮上下文累积后必然超过 64KB
ALTER TABLE ai_conversation
    MODIFY COLUMN context_json LONGTEXT COMMENT '会话上下文快照 JSON';

-- 4) 会话消息：单条正文 + 引用证据
ALTER TABLE ai_conversation_message
    MODIFY COLUMN content_json LONGTEXT COMMENT '消息内容 JSON（正文/证据/指标）';
