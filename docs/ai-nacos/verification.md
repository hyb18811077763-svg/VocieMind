# Nacos 配置管理：验收矩阵（2026-11-15）

## 1. 结论摘要

| 项 | 结果 |
|---|---|
| 代码实现 N0～N5、N7 | 完成 |
| 默认关闭不连远端 | 完成并实测（`ConfigDisabledBootstrapTest` + 18080 启动） |
| 提示词/运行参数动态生效 | 完成，抓 HTTP 请求体验证（`RequestConfigPinningTest`） |
| 请求快照固定 | 完成（A 请求在 V2 发布后仍用 V1） |
| 坏配置/空配置/删除/断线降级 | 完成（保留最后有效版本，不关 AI） |
| 版本/哈希/缓存隔离/运行记录追溯 | 完成（`CacheSnapshotRaceTest`、`RuntimeCacheIsolationTest`、`AiAgentRun` 新列） |
| 状态查询 | 完成（`GET /api/platform/status` → `ai.config`） |
| 真实 Nacos 只读联调 | 完成（服务端 2.1.0，客户端 2.5.1，8848/9848 连通，读取两 Data ID 返回 null） |
| 真实服务端 V1→V2→坏配置→回滚演练 | **未完成**：缺专用 Namespace 与发布授权，见 `integration-report.md` §4 |
| 真实 DeepSeek 30 case 评测 | **未执行**（需 `EAGLE_AI_LIVE_TEST=true` 与有效 key） |

## 2. 测试计数（本次全量运行）

命令：

```bash
EAGLE_NACOS_ENABLED=false EAGLE_AI_LIVE_TEST=false EAGLE_NACOS_LIVE_TEST=false \
  "$EAGLE_MAVEN" -B -f backend/pom.xml test
```

结果：**Tests run: 162, Failures: 0, Errors: 0, Skipped: 2 — BUILD SUCCESS**
（跳过 2 个：`AiLiveEvaluationTest` 真实 DeepSeek 评测、`NacosLiveConfigTest` 真实 Nacos 只读测试，均由环境变量显式开启。）

前端：`node --test frontend/test/aiStream.test.js` 5/5；`npm --prefix frontend run build` → `✓ built in 4.48s`。
打包：`backend/target/eagle-mvp-1.0.0.jar` = 107,433,532 bytes。

### 新增测试（37 例）

| 测试类 | 例数 | 覆盖点 |
|---|---|---|
| `AiConfigParserTest` | 12 | 空/null/非映射、重复键、未知键、凭证字段、错误类型、布尔字符串、越界、NaN、requestTimeout≥modelBudget+1000、64KiB、8000 字符、version 64 位、注释不改 hash/正文改 hash、effective 版本 28 位 |
| `AiConfigSnapshotTest` | 8 | 本地 bootstrap、在途快照不变、幂等、正文变即换版本、坏配置保留旧版、空内容不关 AI、两文档独立、回滚版本可复现 |
| `NacosSubscriberTest` | 4 | dataId/group/timeout 传参、无 publish/removeConfig、close 移除监听、初始值不覆盖新回调、连接失败 DOWN + 本地保留、非法推送保留旧版 |
| `AiPromptComposerTest` | 4 | 空业务措辞仍保留固定协议、占位符原样、analysis 模板、状态无凭据/正文 |
| `CacheSnapshotRaceTest` | 1 | 行写入请求版本而非全局最新版本；V2 不命中 V1 缓存；GET 仍可读旧行 |
| `RuntimeCacheIsolationTest` | 1 | 温度/输出上限变化使 POST 缓存失效、旧行不删、回滚可复用 |
| `RequestConfigPinningTest` | 1 | 抓 HTTP 请求体：V1/V2 的 prompt、temperature、max_tokens 均正确；V2 发布后旧上下文仍 V1 |
| `RuntimeRefreshTest` | 4 | provider=rule 不打模型、agentEnabled=false 只关问答、越界不生效、预算缩小在上下文可见 |
| `ConfigDisabledBootstrapTest` | 1 | Spring 上下文无 `ConfigService` bean、状态 `enabled=false`、来源 LOCAL、连接状态 UNKNOWN |
| `NacosConfigLifecycleTest` | 1 | V1→V2→坏配置→回滚→断线 全链路状态迁移 |
| `NacosLiveConfigTest`（gated） | 1 | 真实 Nacos 只读 getConfig，默认跳过 |

## 3. 场景证据

| 验收要求 | 证据 |
|---|---|
| 新请求用 V2、活动请求保留 V1 | `RequestConfigPinningTest` 断言三份请求体；`NacosConfigLifecycleTest` 断言 `ctxA` 仍 `编辑角色V1`/`temperature=0.1` |
| 坏配置被拒 | `AiConfigParserTest` 各类错误码；`NacosSubscriberTest.invalidPushKeepsPreviousValidVersion`；真实环境 `EMPTY_CONFIG` 日志 |
| 远端掉线旧版可用 | `NacosSubscriberTest.connectFailureKeepsLocalSnapshotAndReportsDown`；`NacosConfigLifecycleTest` 第 5 步（版本不变、来源仍 `NACOS_CLIENT`） |
| 回滚生效 | `AiConfigSnapshotTest.rollbackToOldContentBecomesEffectiveAgain`、`NacosConfigLifecycleTest` 第 4 步（版本回到 `nc1-…` 旧值） |
| 默认关闭不连远端 | `ConfigDisabledBootstrapTest`（无 ConfigService bean）；18080 默认启动无 Nacos 日志 |
| 状态不泄露 | `AiPromptComposerTest.statusHasNoCredentialsOrPromptText`；真实 18080 响应只含 group/dataId/版本/哈希/来源/状态 |
| 启动不被 Nacos 阻塞 | 18080 两种启用场景均正常启动（缺参数 → `LOCAL_BOOTSTRAP_INVALID`；可连 → `UP`），无无限等待 |
| 请求体真的变了 | `RequestConfigPinningTest` 中 `"temperature":0.1` → `0.7`、`"max_tokens":512` → `1024`、业务提示词文本替换 |
| 版本可从运行记录追溯 | `AiAgentRun` 新增 `promptDeclaredVersion`/`runtimeDeclaredVersion`/`promptContentHash`/`runtimeContentHash`/`configSource`，`promptVersion` 写 `effectiveConfigVersion` |

## 4. 敏感字段检查

- 远端 YAML 出现 `apiKey`/`password`/`secret`/`token` 等键 → 整份拒绝（`CREDENTIAL_FIELD`），`AiConfigParserTest` 覆盖。
- `NacosAiProperties` 密码只从 `EAGLE_NACOS_PASSWORD` 读；配置日志不打印 Properties。
- `/api/platform/status` 不返回 serverAddr/namespace/账号/密码/提示词正文/原始异常。
- 运行记录不存提示词正文、Key、模型原始响应。

## 5. 回滚到本地（关闭 Nacos）

```bash
export EAGLE_NACOS_ENABLED=false   # 或从启动脚本移除
# 重启应用 → 不创建客户端、不连远端，使用 resources/ai/config/default-prompts.yaml 与本地 AiProperties
```

## 6. 集成待办（需外部条件）

1. 专用 Namespace + 两份 Data ID 发布，完成真实服务端 V1→V2→坏配置→回滚演练（`integration-report.md` §5）。
2. `EAGLE_AI_LIVE_TEST=true` 跑真实 DeepSeek 30 case 评测，替换 `docs/ai-migration/evaluation-report.md` 中的 “live 未执行”。
3. 服务端升到 3.x 时重验客户端兼容性。
