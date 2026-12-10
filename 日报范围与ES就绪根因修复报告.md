# VoiceMind V2.1 日报范围与 ES 就绪根因修复报告

日期：2026-12-09
依据：`/Users/hanyongbo/Downloads/VoiceMind V2.1 日报范围与 ES 就绪根因修复文档.md`
基线：`9084598` + 单体回迁 + 泳道/租约/质量/前端/二轮联调修复的工作区改动。

## 1. P0 日报显式绑定分析范围（①）

- 新增 `frontend/src/utils/reportScope.mjs`：从用户点击的助手消息取 `confirmedScope`（回执确认范围）→ 历史消息 `scope` → 请求记录 `submitted/confirmed`，构造 `{datasetKey, sku, from, to, platforms}`。
- `AiChat.vue` 的「生成日报」与 `AiAssistantPanel.vue` 的每日生成共用该动作：
  - 每条已验收助手卡片提供「生成日报」按钮，绑定该条回复；
  - 顶部按钮绑定最近一条已验收回复；
  - 缺少商品/日期时不发请求，提示用户先完成带范围的分析；
  - 请求体显式带 `from/to/sku/datasetKey/platforms`，问句写成「基于 2026-11-07 至 2026-11-13 的分析生成日报」，不再发送固定的「今日」。
- 后端沿用 `RouteScopeGate` 的显式页面范围优先规则与 `AnalysisSnapshotStore` 的归属/版本/范围校验；快照不可用才补查，G3/G4 与 `ReportOnDemandService` 幂等保存不变。
- 新增前端 `reportScopeOf/reportQuestion` 测试，覆盖已确认范围绑定、缺字段返回 null。

## 2. P0 Harness 委派契约（④⑤）

- `HarnessAnswerEngine` 主控提示明确：`agent_id` 只能是 `data_agent/evidence_agent/inspection_agent`；`label` 可省略，填写时必须等于 `agent_id`；只能调用 `agent_spawn/agent_send/finalize_answer`，不要直接调用 `task_list` 等控制工具；同步委派、禁止 `timeout_seconds=0` 与 `expose_to_user=true`。
- G3 拒绝 `INVALID_EXPERT_LABEL` 时返回可纠正提示（期望的规范专家 ID），保留真实 agent_id/角色/预算校验；ToolMessageProtocol 继续兜底工具响应成组。
- `agent_send` 的目标仍按 `agent_key`/规范角色标签绑定，不允许借自定义 label 绕过角色检查。

## 3. P0 ES 就绪增加索引覆盖与版本（⑥⑦）

- 非月度查询模式现在也检查读别名是否存在（`QueryService.resolveSearchView`），缺失记入 `missingIndices`。
- `SearchReadinessService.check(datasetKey, from, to)`：
  1. 先验证 AI 实际读目标（月索引或读别名）存在；
  2. 若 `ReviewSyncService` 启用，按数据集与窗口逐日读取 `DayCoverage`（预期/索引可见/待投影/失败/水位/索引版本）；
  3. 任一天未 READY 就返回带 `预期/可见/待投影/失败` 的明确原因，不拿全索引文档数代替数据集覆盖。
- `BusinessReadinessService` 持有导入版本、范围、数据集；导入完成不再直接 READY，ES 未追平进入 `PREPARING`，每 3 秒复检；`/api/readiness` 暴露原因与进度。关系库模式直接 READY。
- 新增测试：别名缺失不 ready、目标存在 ready、别名存在但 201/261 部分投影仍不 ready。

## 4. 验证

- 后端：**869 tests，0 failures，0 errors，3 skipped**。
- 前端：**73 tests，0 failures**；`vite build` 成功。
- 新增/更新：
  - `SearchReadinessServiceTest` 3 项（缺别名、存在、部分投影）；
  - `frontend/tests/answer-history.test.mjs` 增加日报范围绑定；
  - 既有 ToolMessageProtocol/Harness/Readiness/证据测试继续通过。
- 运行态：`/api/health` UP；H2 演示环境 `/api/readiness=READY`，datasetVersion/commentCount 正常。
- 本轮未接真实 ES/真实模型：空 ES 导入到 READY 的时序、201/261 → 82/261 追平、浏览器点击 11 月回复生成日报、报告中心正文与引用仍需隔离环境验收。

## 5. 回退

- 日报入口范围绑定为前端请求参数扩展，后端兼容旧请求体；回退前端版本不影响已发布报告。
- 委派提示与错误反馈为兼容增强，G3 白名单/预算不变。
- ES 覆盖检查可通过 `eagle.search.es.enabled=false` 回到关系库就绪；恢复原导入完成即 READY 只需回退 `BusinessReadinessService` 的 PREPARING 逻辑。
- 证据数量、演示文案、SSE、补问和历史恢复沿用上一轮兼容读法。
