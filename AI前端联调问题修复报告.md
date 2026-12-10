# VoiceMind V2.1 AI 前端联调问题修复报告

日期：2026-12-09
依据：`/Users/hanyongbo/Downloads/VoiceMind V2.1 AI 前端联调问题修复文档.md`
基线：`9084598` + 单体回迁 + AI 泳道/租约/质量/联调差异修复的工作区改动。基准样本演示护肤精华 A（2026-11-07~2026-11-13，261 条 / 82 条负面 / 31.42%）行为保持不变。

## 1. 演示 ES 读写别名（①）

- 新增 `backend/src/main/resources/application-es-demo.yml`：测试/演示环境写入与读取统一为 `eagle-mvp-reviews`，关闭月度索引与 sandbox 后缀，避免「写 `eagle-mvp-reviews`、AI 读 `eagle-mvp-reviews-sandbox`」导致首次 T1 别名不存在。
- 标准步骤：启动 ES → `SPRING_PROFILES_ACTIVE=es-demo ./start-dev.sh --prod` → 导入/reindex → 浏览器验证 261/82/31.42%；该 profile 仅用于隔离测试/演示，生产仍用 official-v2 月度索引。
- `QueryService.resolveSearchView` 在索引/别名缺失时记录可理解的 `query.index not ready prefix/alias/missing` 告警，上层继续返回数据未就绪原因。
- 真实 ES 的空索引导入、别名错指与数据集隔离仍需部署环境验收。

## 2. 评论证据字段与演示文案（②）

- `frontend/src/utils/answer.mjs` 的证据归一化扩展为 `evidence > quotes > evidencePoints > items` 优先级；`quotes` 映射评论 ID/原文/SKU/平台/时间，按稳定 `commentId` 去重，保留旧记录格式。
- 实时、历史恢复、断线重连共用同一 `normalizeAnswer`，不会出现「实时有卡、刷新没卡」。
- 后端回答体新增 `demoSource`（数据集 `:demo`）；`AiChat.vue` 证据区显示「演示评论原文」标识。
- 新增/扩展 `frontend/tests/answer-history.test.mjs`：quotes 归一化、去重、`demoSource`、旧 `evidencePoints` 兼容。

## 3. 复杂分析部分交付（③）

- `HarnessAnswerEngine`：主控未完成收口但 `ResultRegistry` 已有通过 G3 的可信事实时，不再直接返回 `HARNESS_RESULT_INCOMPLETE`；改为用已验收事实构造 `harness-partial / PARTIAL` 回答，保留趋势/指标/证据，写入 `HARNESS_PARTIAL_DELIVERY` 缺项，交 G4 校验后交付。
- 零可信事实、鉴权拒绝、关键完整性失败仍按契约失败。
- 预算默认调整为 8 工具 / 10 模型（模型 30s、请求 45s），与上一轮预算保留线配合；`GatedChatModel` 记录各次模型调用。
- 新增测试：有可信事实但无 finalizedDraft 时返回 PARTIAL，指标保留、缺项可追踪。

## 4. 实时范围与失败历史（④）

- `useChatRequest` 收到 `route_resolved/scope` 时立即写入当前助手消息的 `confirmedScope`，实时卡片不必等 completed 才显示后端确认范围。
- `ConversationResultSink.finish` 在失败/取消时写一条 ASSISTANT 历史消息（含 `text/status/errorCode/retryable/answer`），刷新后失败原因和重试入口不再丢失；成功消息唯一约束保持不变。
- `chatHistory.toUiMessage` 从历史内容恢复 `status/errorCode/retryable`，正常/降级/失败/取消分别展示各自最新终态。
- 历史与实时合并仍按 `requestId + role` 去重，不覆盖已确认范围。

## 5. 折线图例（⑤）

- `AssistantMiniChart.vue` 多条折线（逐日总量/负面量）增加常驻图例：颜色与线一致，顶部自动换行，`grid.top` 为图例留空间；窄屏不遮挡坐标轴。
- 保留日期顺序、单位、tooltip、双轴、null 断点与刷新恢复。

## 6. 验证

- 后端：**864 tests，0 failures，0 errors，3 skipped**。
- 前端：**71 tests，0 failures**；`vite build` 成功。
- 新增覆盖：Harness 部分交付、quotes 证据归一化/去重/演示标识、旧 evidencePoints 兼容。
- 运行态基准（前一轮同环境）：T1 261/82/31.42 行为未被本次改动破坏；本轮未接真实 ES/浏览器，最终以 `application-es-demo.yml` 标准步骤复验。

## 7. 仍需部署环境验收

- 空 ES 按标准步骤导入后，浏览器查到 261/82/31.42；读别名缺失/错指时的就绪告警与数据集隔离；
- 真实 SSE/历史记录中 quotes 原文卡片、刷新保留、无证据不显示空区块；
- 真实模型桩控制专家延迟/汇总超时，确认有事实交付部分答案、无事实稳定失败；
- 成功/失败混合会话刷新后的状态、范围、重试入口，SSE 重连不重复不覆盖；
- 折线图例在窄屏、窗口缩放、刷新恢复下的布局。

## 8. 回退

- ES 配置按 profile 独立，回退只需切回生产 profile 并恢复原别名；
- 证据归一化兼容旧字段，回退前端版本不改变后端 `quotes` 输出；
- Harness 部分交付无新增配置开关，如需恢复严格失败可回退 `HarnessAnswerEngine` 该分支；
- 失败历史消息为兼容追加，不影响已有成功记录。
