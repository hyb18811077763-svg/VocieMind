-- =============================================================================
-- VoiceMind 长文本列对齐（2026-11-26）—— 让 `spring.jpa.hibernate.ddl-auto=validate` 能启动
--
-- 【为什么必须做这件事】
--   本仓库用 `ddl-auto: validate` 在 mysql profile 下启动。Hibernate 6 的 SchemaValidator
--   逐列比对「实体声明的类型」与「information_schema 里的类型」，不一致就直接
--   SchemaManagementException，应用起不来。之前真机启动失败的原文是：
--
--     Schema-validation: wrong column type encountered in column [answer_json]
--     in table [ai_agent_run]; found [longtext (Types#LONGVARCHAR)],
--     but expecting [tinytext (Types#CLOB)]
--
--   根因不是列「太小」，而是实体用 `@Lob String`：Hibernate 6 的 MySQL 方言把 CLOB
--   渲染成 **tinytext**（255 字节），而库里已经是 LONGTEXT。两边对不上，validate 就报错。
--   业务上还有一个更早的隐患：tinytext 写长 JSON 会静默截断 / "Data too long for column"，
--   回答看着成功、落库却是坏 JSON。
--
--   结论（已写进实体注释，别改回）：
--     * 长 JSON / 正文 / 证据列  → 列 LONGTEXT，实体 `@Column(columnDefinition = "LONGTEXT")`
--     * 中等长度的文本（预览、错误明细）→ 列 TEXT，实体 `columnDefinition = "TEXT"`
--     * 短标识（id / hash / 状态 / 版本号）→ 继续 VARCHAR(n)，实体用 `length = n`
--     * 任何文本列都不要再写 `@Lob`：在 MySQL 上它等于 tinytext(255B)。
--
-- 【本脚本的边界】
--   * 只做 MODIFY COLUMN（放宽，不收紧），不 DROP 表/列，不 UPDATE/INSERT/DELETE 任何数据。
--   * 全长文本列由小改大不丢数据；重复执行结果一致（幂等）。MySQL 5.7+/8.0 均可。
--   * 列注释统一改成中文说明，便于 DBA 一眼看出「这列为什么是 LONGTEXT」。
--   * 不改字符集/排序规则（沿用表默认 utf8mb4），不改 NULL 约束（原 NOT NULL 的仍 NOT NULL）。
--
-- 【执行顺序】
--   1. db/ai-v2-20261126.sql    —— 只覆盖 ai_* 四张表的 8 个列（answer_json / tool_trace_json /
--      context_json / route_hint_json / content_json / question）。若已执行过，可跳过。
--   2. db/20261126-schema-align.sql（本文件）—— 是上面那份的超集，整库一次性对齐。
--      两者重复的列（ai_agent_run.answer_json 等）改后的类型完全一致，谁先谁后都不会冲突；
--      没有执行过 1 时，只执行本文件即可（推荐）。之后的发布只跑本文件。
--
--   执行（由 DBA/发布脚本执行，应用启动绝不自动改表）：
--     mysql -h127.0.0.1 -P13306 -uroot -p voicemind_v3 < db/20261126-schema-align.sql
--
-- 【清单来源】information_schema.columns（2026-11-26 实测 voicemind_v3）：
--   table                 column                 原类型         目标类型   原因
--   ai_agent_run          answer_json            longtext       LONGTEXT   答案 JSON，含 metrics/evidence，几百 KB 属正常
--   ai_agent_run          tool_trace_json        longtext       LONGTEXT   工具调用轨迹，轮次多时超 64KB
--   ai_v2_request         answer_json            longtext       LONGTEXT   回答 JSON（gate/trusted/conditionals）
--   ai_v2_request         context_json           tinytext       LONGTEXT   冻结的 QueryContext，超 255 字节必现
--   ai_v2_request         route_hint_json        tinytext       LONGTEXT   路由提示 JSON
--   ai_v2_request         question               varchar(2000)  TEXT       用户问题可多行/长文本
--   ai_v2_route_draft     intent_json            tinytext       LONGTEXT   意图 JSON
--   ai_v2_route_draft     missing_fields_json    tinytext       LONGTEXT   待补字段 JSON（可含候选列表）
--   ai_v2_route_draft     candidates_json        tinytext       LONGTEXT   候选数据集/商品 JSON
--   ai_v2_route_draft     question               varchar(2000)  TEXT       与 ai_v2_request.question 同源同宽
--   ai_conversation       context_json           tinytext       LONGTEXT   会话上下文快照，多轮累积必超
--   ai_conversation_message content_json         longtext       LONGTEXT   单条消息正文 + 引用证据
--   ai_explain_cache      payload                tinytext       LONGTEXT   完整 ExplainResponse JSON（NOT NULL）
--   ai_qa_cache           payload                tinytext       LONGTEXT   完整 QaResponse JSON（NOT NULL）
--   ai_report_cache       payload                tinytext       LONGTEXT   完整 ReportResponse JSON（NOT NULL）
--   report_job            ai_config_snapshot     longtext       LONGTEXT   冻结的 AI 配置
--   report_run            config_snapshot        longtext       LONGTEXT   本轮冻结的提示词与运行参数
--   report_run            validation_json        tinytext       LONGTEXT   四类校验明细，长报告必超
--   report_snapshot       payload                longtext       LONGTEXT   结构化统计 + 证据（线上允许 NULL，保持不动）
--   report_snapshot_doc   body                   longtext       LONGTEXT   日报正文（Markdown/HTML 全文）
--   report_version        snapshot_steps         longtext       LONGTEXT   发布步骤 JSON
--   report_version        payload                longtext       LONGTEXT   完整报告 JSON
--   report_version        validation_detail      tinytext       LONGTEXT   校验结论明细
--   review_import_row     content_preview        tinytext       TEXT       导入预览，64KB 足够
--   raw_capture           source_id              longtext       LONGTEXT   与历史数据一致，不收窄
--   raw_capture           raw_content            longtext       LONGTEXT   原始评论正文
--   raw_capture           cleaned_content        longtext       LONGTEXT   清洗后的正文
--   raw_capture           reason                 longtext       LONGTEXT   清洗失败原因
--   raw_capture           duplicate_source_id    longtext       LONGTEXT   命中的重复来源 ID
--   ops_crawl_batch       failure_details        longtext       LONGTEXT   逐条失败明细
--   fact_alert_record     fact_snapshot          longtext       LONGTEXT   触发时的指标快照
--   fact_alert_record     rule_snapshot          longtext       LONGTEXT   触发时的规则快照
--   gov_review            content                text           LONGTEXT   待审评论正文
--   nlp_task              content                text           LONGTEXT   NLP 输入正文
--   nlp_task              baidu_opinions         text           LONGTEXT   百度观点标签 JSON
--   nlp_review_doc        doc_json               longtext       LONGTEXT   复核后的结构化 NLP 结果
--   collect_outbox        message                longtext       LONGTEXT   版本化 MQ 消息体（NOT NULL）
--   collect_outbox        last_error             text           TEXT       最近一次派发失败原因
--   collect_result_outbox message                longtext       LONGTEXT   采集结果 MQ 消息体（NOT NULL）
--   collect_result_outbox last_error             text           TEXT       最近一次投递失败原因
--   collect_audit_log     detail                 text           TEXT       审计明细
--   collect_coverage      note                   text           TEXT       覆盖说明
--   collect_task          error_message          text           TEXT       任务失败原因
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1) AI 执行记录：答案正文 + 工具轨迹
--    原类型 longtext（已被 ai-v2-20261126.sql 扩过）；这里重述一次，保证单跑本文件即可。
-- ---------------------------------------------------------------------------
ALTER TABLE ai_agent_run
    MODIFY COLUMN answer_json     LONGTEXT NULL COMMENT '最终答案 JSON（超 64KB 属正常；必须 LONGTEXT，实体禁止写 @Lob）',
    MODIFY COLUMN tool_trace_json LONGTEXT NULL COMMENT '工具调用轨迹 JSON（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 2) AI v2 请求：答案 / 冻结上下文 / 路由提示 / 问题
--    context_json、route_hint_json 实测仍是 tinytext(255B)，是本次 validate 的失败点之一。
--    question 由 varchar(2000) 放宽到 TEXT：多行长问题 + 与 ai_v2_route_draft.question 同宽。
-- ---------------------------------------------------------------------------
ALTER TABLE ai_v2_request
    MODIFY COLUMN answer_json     LONGTEXT NULL COMMENT '回答 JSON（含 gate/trusted/conditionals；必须 LONGTEXT）',
    MODIFY COLUMN context_json    LONGTEXT NULL COMMENT '冻结的 QueryContext JSON（必须 LONGTEXT，别改回 tinytext）',
    MODIFY COLUMN route_hint_json LONGTEXT NULL COMMENT '路由提示 JSON（必须 LONGTEXT）',
    MODIFY COLUMN question        TEXT     NULL COMMENT '用户问题（可含长文本/多行；实体 columnDefinition=TEXT）';

-- ---------------------------------------------------------------------------
-- 3) 路由草案：意图 / 待补字段 / 候选（三列实测均为 tinytext，候选列表一长就写不进去）
-- ---------------------------------------------------------------------------
ALTER TABLE ai_v2_route_draft
    MODIFY COLUMN intent_json         LONGTEXT NULL COMMENT '意图 JSON（必须 LONGTEXT）',
    MODIFY COLUMN missing_fields_json LONGTEXT NULL COMMENT '待补字段 JSON（必须 LONGTEXT）',
    MODIFY COLUMN candidates_json     LONGTEXT NULL COMMENT '候选数据集/商品 JSON（必须 LONGTEXT）',
    MODIFY COLUMN question            TEXT     NULL COMMENT '与 ai_v2_request.question 同源同宽（TEXT）';

-- ---------------------------------------------------------------------------
-- 4) 会话：多轮上下文累积后必然超过 tinytext
-- ---------------------------------------------------------------------------
ALTER TABLE ai_conversation
    MODIFY COLUMN context_json LONGTEXT NULL COMMENT '会话上下文快照 JSON（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 5) 会话消息：单条正文 + 引用证据
-- ---------------------------------------------------------------------------
ALTER TABLE ai_conversation_message
    MODIFY COLUMN content_json LONGTEXT NULL COMMENT '消息内容 JSON（正文/证据/指标；必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 6) 三类缓存：三列实测都是 tinytext 且 NOT NULL
--    注意：这里必须显式保留 NOT NULL。MODIFY 会把列定义整体替换，漏写 NOT NULL 就等于放宽约束
--    （虽然不违反 validate，但会让「缓存必须可用」的语义悄悄变化）。
-- ---------------------------------------------------------------------------
ALTER TABLE ai_explain_cache
    MODIFY COLUMN payload LONGTEXT NOT NULL COMMENT '完整 ExplainResponse JSON（必须 LONGTEXT，NOT NULL 不可去掉）';

ALTER TABLE ai_qa_cache
    MODIFY COLUMN payload LONGTEXT NOT NULL COMMENT '完整 QaResponse JSON（必须 LONGTEXT，NOT NULL 不可去掉）';

ALTER TABLE ai_report_cache
    MODIFY COLUMN payload LONGTEXT NOT NULL COMMENT '完整 ReportResponse JSON（必须 LONGTEXT，NOT NULL 不可去掉）';

-- ---------------------------------------------------------------------------
-- 7) 报表任务：冻结的 AI 配置（首轮领取时写一次，之后只读）
-- ---------------------------------------------------------------------------
ALTER TABLE report_job
    MODIFY COLUMN ai_config_snapshot LONGTEXT NULL COMMENT '冻结的 AI 配置 JSON（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 8) 报表运行：配置快照 + 校验明细
--    validation_json 实测 tinytext；四类校验（数值/口径/引用/时点）明细长报告一定超 255 字节。
-- ---------------------------------------------------------------------------
ALTER TABLE report_run
    MODIFY COLUMN config_snapshot  LONGTEXT NULL COMMENT '本轮冻结的提示词与运行参数 JSON（必须 LONGTEXT）',
    MODIFY COLUMN validation_json  LONGTEXT NULL COMMENT '四类校验明细 JSON（必须 LONGTEXT，别改回 tinytext）';

-- ---------------------------------------------------------------------------
-- 9) 报表快照 / 正文文档
-- ---------------------------------------------------------------------------
-- 注意：payload 在实体里写了 nullable=false，但线上列一直是允许 NULL（validate 不校验可空性）。
-- 这里保持 NULL，不趁机收紧约束：收紧与本次「长文本对齐」无关，且存量行可能已有 NULL。
ALTER TABLE report_snapshot
    MODIFY COLUMN payload LONGTEXT NULL COMMENT '结构化统计 + 证据 JSON（必须 LONGTEXT）';

ALTER TABLE report_snapshot_doc
    MODIFY COLUMN body LONGTEXT NULL COMMENT '日报正文全文（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 10) 报表版本：发布步骤 / 完整报告 / 校验结论（validation_detail 实测 tinytext）
-- ---------------------------------------------------------------------------
ALTER TABLE report_version
    MODIFY COLUMN snapshot_steps    LONGTEXT NULL COMMENT '发布步骤 JSON（必须 LONGTEXT）',
    MODIFY COLUMN payload           LONGTEXT NULL COMMENT '完整报告 JSON（必须 LONGTEXT）',
    MODIFY COLUMN validation_detail LONGTEXT NULL COMMENT '校验结论明细（必须 LONGTEXT，别改回 tinytext）';

-- ---------------------------------------------------------------------------
-- 11) 评论导入行：预览列只要 TEXT（实测 tinytext，中文一行就撑爆）
--     预览是「前若干字符」，没必要升到 LONGTEXT；实体用 columnDefinition = "TEXT"。
-- ---------------------------------------------------------------------------
ALTER TABLE review_import_row
    MODIFY COLUMN content_preview TEXT NULL COMMENT '评论文本预览（TEXT 足够；不要用 tinytext/@Lob）';

-- ---------------------------------------------------------------------------
-- 12) 原始采集：正文与来源标识（库中已是 LONGTEXT，历史数据不能收窄，这里只固定类型 + 注释）
-- ---------------------------------------------------------------------------
ALTER TABLE raw_capture
    MODIFY COLUMN source_id           LONGTEXT NULL COMMENT '来源侧评论/商品标识（历史数据为 LONGTEXT，不收窄）',
    MODIFY COLUMN raw_content         LONGTEXT NULL COMMENT '原始评论正文（必须 LONGTEXT）',
    MODIFY COLUMN cleaned_content     LONGTEXT NULL COMMENT '清洗后的正文（必须 LONGTEXT）',
    MODIFY COLUMN reason              LONGTEXT NULL COMMENT '清洗/校验失败原因（必须 LONGTEXT）',
    MODIFY COLUMN duplicate_source_id LONGTEXT NULL COMMENT '命中的重复来源 ID（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 13) 采集批次：逐条失败明细
-- ---------------------------------------------------------------------------
ALTER TABLE ops_crawl_batch
    MODIFY COLUMN failure_details LONGTEXT NULL COMMENT '逐条失败明细 JSON（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 14) 预警记录：指标快照 + 规则快照（事后复盘全靠这两列，不能截断）
-- ---------------------------------------------------------------------------
ALTER TABLE fact_alert_record
    MODIFY COLUMN fact_snapshot LONGTEXT NULL COMMENT '触发时的指标快照 JSON（必须 LONGTEXT）',
    MODIFY COLUMN rule_snapshot LONGTEXT NULL COMMENT '触发时的规则快照 JSON（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 15) 舆情审核：待审正文（实测 text，实体已是 LONGTEXT，统一到 LONGTEXT）
-- ---------------------------------------------------------------------------
ALTER TABLE gov_review
    MODIFY COLUMN content LONGTEXT NULL COMMENT '待审评论正文（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 16) NLP 任务：输入正文 + 百度观点
--     两列实测都是 text(64KB)。观点 JSON 在长评论/多标签时可能逼近上限，
--     与实体 columnDefinition="LONGTEXT" 对齐。
-- ---------------------------------------------------------------------------
ALTER TABLE nlp_task
    MODIFY COLUMN content         LONGTEXT NULL COMMENT 'NLP 输入正文（必须 LONGTEXT）',
    MODIFY COLUMN baidu_opinions  LONGTEXT NULL COMMENT '百度观点标签 JSON（必须 LONGTEXT）';

-- ---------------------------------------------------------------------------
-- 17) NLP 复核结果：结构化文档
-- ---------------------------------------------------------------------------
ALTER TABLE nlp_review_doc
    MODIFY COLUMN doc_json LONGTEXT NOT NULL COMMENT '复核后的结构化 NLP 结果 JSON（必须 LONGTEXT，NOT NULL 不可去掉）';

-- ---------------------------------------------------------------------------
-- 18) 采集 Outbox / 结果 Outbox：消息体（NOT NULL）+ 最近错误（TEXT）
--     消息体必须是 LONGTEXT：Hibernate 6 若按 @Lob 建列会收窄成 tinytext，
--     一条带证据的采集消息就写不进去。
-- ---------------------------------------------------------------------------
ALTER TABLE collect_outbox
    MODIFY COLUMN message    LONGTEXT NOT NULL COMMENT '版本化 MQ 消息体 JSON（必须 LONGTEXT，NOT NULL 不可去掉）',
    MODIFY COLUMN last_error TEXT     NULL COMMENT '最近一次派发失败原因（TEXT 足够）';

ALTER TABLE collect_result_outbox
    MODIFY COLUMN message    LONGTEXT NOT NULL COMMENT '采集结果 MQ 消息体 JSON（必须 LONGTEXT，NOT NULL 不可去掉）',
    MODIFY COLUMN last_error TEXT     NULL COMMENT '最近一次投递失败原因（TEXT 足够）';

-- ---------------------------------------------------------------------------
-- 19) 采集审计 / 覆盖 / 任务错误：TEXT 级别，重述以保证「单跑本文件」即完整
-- ---------------------------------------------------------------------------
ALTER TABLE collect_audit_log
    MODIFY COLUMN detail TEXT NULL COMMENT '审计明细（TEXT 足够）';

ALTER TABLE collect_coverage
    MODIFY COLUMN note TEXT NULL COMMENT '覆盖说明（TEXT 足够）';

ALTER TABLE collect_task
    MODIFY COLUMN error_message TEXT NULL COMMENT '任务失败原因（TEXT 足够）';

-- ---------------------------------------------------------------------------
-- 20) 自检：执行完应看到下面每一行都是目标类型（预期 0 行 tinytext）
--     若还有 tinytext，说明有列没被本脚本覆盖，请补到对应小节并重跑。
-- ---------------------------------------------------------------------------
-- SELECT table_name, column_name, column_type, is_nullable
--   FROM information_schema.columns
--  WHERE table_schema = DATABASE()
--    AND data_type IN ('tinytext','text','mediumtext','longtext')
--  ORDER BY table_name, ordinal_position;
