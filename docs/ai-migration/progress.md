# 实施进度

- [x] 任务 1 备份、基线、验证入口
- [x] 任务 2 共享取数 AiFactsService、AiOutputValidator、无循环依赖上下文测试
- [x] 任务 3 AgentScope 2.0.4 真实 SDK + 本地假模型测试（URL/DeepSeek 格式/结构化草稿）
- [x] 任务 4 7 工具 bridge、预算、证据绑定、动作白名单
- [x] 任务 5 全入口统一到 Facade、纯 Java RuleAiAnalyzer、删除 AiClient 三处直连
- [ ] 任务 6 缓存 engineVersion/promptVersion（按原行为兼容，未新增列）
- [x] 任务 7 会话表、归属 cookie、SSE、幂等、取消、重启清理
- [x] 任务 8 前端 SSE 解析、停止生成、服务端历史恢复
- [x] 任务 9 运行记录与 /api/ai/runs（默认关闭）
- [x] 任务 10 30 个评测 case、离线结构校验、真实模型测试（待有 key 时执行）
- [x] 任务 11 删除 eagle-ai、PythonAiAnalyzerClient、LocalAiAnalyzerAdapter、AiClient、内部工具 HTTP 端点
- [x] 任务 12 离线全量测试、18080 独立实例验收

## 修复批次 fix-v2（2026-11-15，对应缺陷修复实施书 F0～F8）

- [x] F0 备份 `备份/mvp-agentscope修复前-20261115-163205.tgz`（64M），记录 `fix-progress.md`
- [x] F1 逐句证据/商品/日期/风险校验（`AiOutputValidator` 重写，删 `resolveUniqueSuffix`，加 FABRICATED_NUMBER）
- [x] F2 `AiRunCoordinator` + `AiActiveRunRegistry` + `GatedChatModel`，纯规则兜底只降一次
- [x] F3 SSE 工具事件、取消传播、`GET/POST /runs/{requestId}[/cancel]`、终态条件更新先于 completed
- [x] F4 最近 10 轮/50 条、双游标翻页、真实 datasetVersion
- [x] F5 缓存三版本隔离（engine=agentscope-2.0.4-fix-v2，prompt=fix-v2）
- [x] F6 运行记录真实计数与 usage（缺失写 null）、真实分页/统计
- [x] F7 30 case 离线业务执行（36 轮，rule 分支），live 仍单独显式开启
- [x] F8 全量测试 124 例 0 失败 1 跳过；前端 node test 5/5；build 通过；18080 端到端验证
- [ ] live 30 case 真实模型评测：需 key + `EAGLE_AI_LIVE_TEST=true`，本轮未执行
