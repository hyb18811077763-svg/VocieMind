# Nacos 提示词与 AI 参数管理：发布与回滚手册

> 适用于 Nacos 2.x（本机实测服务端 2.1.0 standalone，客户端 `nacos-client:2.5.1`）。
> 应用**只读**订阅配置，没有任何写 Nacos 的接口或代码路径。

## 1. 资源身份

| 项 | 值 |
|---|---|
| Data ID（提示词） | `eagle-ai-prompts.yaml` |
| Data ID（运行参数） | `eagle-ai-runtime.yaml` |
| Group | `EAGLE_AI` |
| Namespace | 专用 Namespace **ID**（不是显示名称），由 `EAGLE_NACOS_NAMESPACE` 传入 |

不要用 `public` 或别的项目空间承载这两份配置，避免误读他人配置。

## 2. 首次发布（控制台操作，由维护账号完成）

1. 在 Nacos 控制台新建/选用**专用** Namespace（如 `eagle-ai-dev`），记下它的 Namespace ID。
2. 配置管理 → 新建配置：
   - Data ID `eagle-ai-prompts.yaml`，Group `EAGLE_AI`，格式 YAML，内容取自 `backend/src/main/resources/nacos-examples/eagle-ai-prompts.yaml`。
   - Data ID `eagle-ai-runtime.yaml`，Group `EAGLE_AI`，格式 YAML，内容取自 `backend/src/main/resources/nacos-examples/eagle-ai-runtime.yaml`。
3. 应用侧设置环境变量并重启一次（首次启用需要重启；之后改内容不需要重启）：

```bash
export EAGLE_NACOS_ENABLED=true
export EAGLE_NACOS_SERVER_ADDR=127.0.0.1:8848
export EAGLE_NACOS_NAMESPACE=<专用 Namespace ID>
export EAGLE_NACOS_GROUP=EAGLE_AI
# 需要鉴权时，账号只读权限即可；密码只放环境变量
export EAGLE_NACOS_USERNAME=<只读账号>
export EAGLE_NACOS_PASSWORD=<密码>
```

4. 打开 `GET /api/platform/status`，检查 `ai.config`：
   - `promptsSource` / `runtimeSource` = `NACOS_CLIENT`
   - `connectionStatus` = `UP`
   - `effectiveConfigVersion` 以 `nc1-` 开头（共 28 字符）

## 3. 日常变更（不需要重启）

1. 控制台编辑 Data ID 内容，**提升 `version`**（如 `prompt-v2`）。
2. 保存后秒级生效：新请求使用新内容；**正在执行的请求继续用旧快照**。
3. 校验 `/api/platform/status` 的 `promptDeclaredVersion`、`promptContentHash`、`effectiveConfigVersion` 是否变化。
4. 两份文档独立发布：可以「新提示词 + 原运行参数」。需要成套变更时先测兼容，再依次发布。

## 4. 回滚

| 场景 | 操作 |
|---|---|
| 内容有问题 | 在 Nacos「历史版本」里回滚到上一个合法版本 → 保存 → 确认 hash 变化 |
| 需要完全停用 Nacos | 设 `EAGLE_NACOS_ENABLED=false` 并重启；应用回落到内置默认（不连远端、不建客户端） |
| Nacos 整体不可用 | 不重启也可以：已生效的最后有效版本继续在内存中服务；重启后才回落到本地默认 |

回滚到旧内容会得到与旧版本相同的 `effectiveConfigVersion`，对应旧缓存可以合法复用（不清库）。

## 5. 坏配置与故障语义

- 内容非法（缺字段、类型不符、越界、未知键、含凭证字段、超过 64KiB）：**整份拒绝**，保留上一条有效版本，`lastRejectedReason` 记录受控错误码（`YAML_INVALID` / `MISSING_FIELD` / `TYPE_MISMATCH` / `OUT_OF_RANGE` / `UNKNOWN_FIELD` / `TOO_LARGE` / `CREDENTIAL_FIELD` / `EMPTY_CONFIG`）。
- 空串 / 删除配置：同样视为拒绝，**不会把 AI 关掉**。
- 连接失败 / 鉴权失败：保留最后有效内存快照，状态标记 `connectionStatus=DOWN` 与 `connectionReason=CONNECT_FAILED`/`AUTH_FAILED`；恢复后自动继续监听，无需重启。
- 启用但 `server-addr` 或 `namespace` 缺失：`connectionStatus=LOCAL_BOOTSTRAP_INVALID`，保持本地默认，不会误连 public。

## 6. 硬边界（远端不能改）

- 连接身份、`apiKey`、模型 `baseUrl`/`endpointPath`、数据库、线程池、CORS、`engineVersion`。
- 安全与输出协议（工具白名单、证据占位符、JSON-only、风险下限、动作 ID 约束）固定在 `AiPromptProtocol`，远端只能改 role/guidance/examples。
- 远端上限是代码常量：YAML ≤64KiB、单段文本 ≤8000 字符、provider ∈ {agentscope, rule}、model ∈ {deepseek-chat}、temperature 0～1、输出 Token 128～4096、模型预算 2000～20000ms、整次预算 ≤25000ms、工具 1～3 次、模型调用 1～4 次、历史 1～10 轮 / 2000～20000 字符。
- 并发数、队列容量、排队等待仍是本地启动配置，不从 Nacos 热更。

## 7. 只读验证命令

```bash
# 默认：不连 Nacos 的全量回归
EAGLE_NACOS_ENABLED=false EAGLE_AI_LIVE_TEST=false EAGLE_NACOS_LIVE_TEST=false \
  "$EAGLE_MAVEN" -B -f backend/pom.xml test

# 真实 Nacos 只读连通性（不发布、不删除）
EAGLE_NACOS_LIVE_TEST=true EAGLE_NACOS_SERVER_ADDR=127.0.0.1:8848 \
  EAGLE_NACOS_NAMESPACE=<专用 Namespace ID> \
  "$EAGLE_MAVEN" -B -f backend/pom.xml -Dtest=NacosLiveConfigTest test
```
