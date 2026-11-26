# N0 基线：现状盘点（2026-11-15）

## 版本与仓库

- 项目：`/Users/hanyongbo/就业项目/mvp`（非 Git 仓库，`git status` 无输出；未初始化，未提交）。
- 源码备份：`备份/mvp-nacos前-20261115-194135.tgz`（8.9M，436 entries，186 个 `.java`，排除 `frontend/node_modules`、`backend/target`、`logs`、`backend/data`）。
- 技术栈不变：JDK 17、Spring Boot 3.5.16、AgentScope Java 2.0.4、DeepSeek、JPA/H2、Vue 3、JUnit 5。
- 唯一新增依赖：`com.alibaba.nacos:nacos-client:2.5.1`（只读订阅用；未引 Spring Cloud Alibaba、未引服务发现、未引 Spring AI）。

## 本次迁移前的提示词真实调用点

| 位置 | 内容 | 处置 |
|---|---|---|
| `ai/agentscope/AgentScopeAiAnalyzer.SYSTEM_PROMPT` | Agent 工具问答系统提示词（JSON-only、证据占位符、subjectSku/日期） | 业务措辞迁到 `resources/ai/config/default-prompts.yaml`；安全/输出协议固化到 `AiPromptProtocol` |
| `ai/agentscope/AgentScopeAiAnalyzer.ANALYZE_PROMPT` | 分析说明提示词 | 同上，走 `prompts.analysis` |
| `AiDemoService.REPORT_SYSTEM_PROMPT` / `QA_SYSTEM_PROMPT` | 迁移后已无调用（死常量） | 已删除（确认无调用）；不为其建远端字段 |

本地默认模板 `default-prompts.yaml` 从上面两份**有效**提示词的业务措辞提取（9 条 Agent guidance + 分析 guidance），没有被简化为示例级措辞。

## 动态候选读取点（AiProperties）

| 读取点 | 迁移前 | 迁移后 |
|---|---|---|
| `AgentScopeModelFactory` | 实时读 `model`，temperature 硬编码 0 | `create(snapshot)`：model/temperature/maxOutputTokens 来自快照；key/baseUrl/endpointPath 仍本地 |
| `AgentScopeAiAnalyzer` | 硬编码 prompt + `GenerateOptions.temperature(0)` | 用 `AiPromptComposer` + 快照参数 |
| `AiRunContext` | 无快照字段 | `config()` 持有请求快照 |
| `AiRunCoordinator` | 构造器复制预算/次数 | 新上下文按快照 runtime 设预算/次数；并发/队列仍本地 |
| `AiCacheStore` | `currentVersion()` 每次实时读 | 新增 `currentVersion(snapshot)` 与显式版本读写；无快照方法标 `@Deprecated` |
| `AiConversationService` | `startRun` 取 `properties.promptVersion` | `startRun(..., snapshot)` 写 effective 版本 + 声明版本/哈希/来源 |
| `AiConversationService.history` | 读 `historyTurns/historyChars` | `history(id, runtime)` 按快照限制 |
| `PlatformAiFacade` | provider/agent 开关读 properties | 请求内读 `context.runtime()`；状态查询才回读当前配置 |

## 改动前测试基线

- 后端：124 例 / 0 失败 / 1 跳过（跳过=真实 DeepSeek 评测），BUILD SUCCESS。
- 前端：`node --test frontend/test/aiStream.test.js` 5/5；`npm --prefix frontend run build` 通过。
- 约定：离线测试只打本机假模型（`127.0.0.1:19099` 或进程内 `HttpServer`），不请求真实 DeepSeek；live 必须显式开关。

## 真实 Nacos 实例（只读确认）

见 `integration-report.md`：本机 `127.0.0.1:8848` 有 Nacos **2.1.0 standalone**，gRPC 9848 可连，**未发现 EAGLE_AI 专用 Namespace**，两份 Data ID 均未发布。本次未修改该实例的任何配置、端口、账号。
