# 真实 Nacos 联调记录（2026-11-15）

## 1. 实例事实（只读确认，未做任何修改）

| 项 | 实测值 | 方法 |
|---|---|---|
| 地址 | `127.0.0.1:8848` | 本机 |
| 服务端版本 | **2.1.0**，standalone | `GET /nacos/v1/console/health/readiness` → `OK`；`GET /nacos/v1/console/server/state` |
| gRPC 端口 | 9848 可连 | `nc -z 127.0.0.1 9848` succeeded |
| Namespace 列表 | `public`、`3fb8d838-…`（chain-cloud-agent-server，5 条配置）、`ecae68ba-…`（chain-cloud，32 条配置） | `GET /nacos/v1/console/namespaces` |
| EAGLE_AI 专用 Namespace | **不存在** | 同上 |
| `EAGLE_AI` 组下的两份 Data ID | **未发布**（读取返回 null） | 见第 3 节 |

结论：有可用实例，但**没有专用命名空间**，也没有本项目的远端配置。

## 2. 客户端兼容性

- 客户端：`com.alibaba.nacos:nacos-client:2.5.1`（固定基线，不宣称最新）。
- 服务端 2.1.0 + 客户端 2.5.1：`NacosFactory.createConfigService` → `getServerStatus()` → `getConfig(...)` 均正常返回，无异常、无版本告警阻断。
- 说明：客户端 2.x 与服务端 2.x 走 gRPC（9848），本次连通性已实测；跨大版本（3.x 服务端）未验证。

## 3. 只读联调实测

### 3.1 独立 live 测试（默认跳过）

```bash
EAGLE_NACOS_LIVE_TEST=true EAGLE_NACOS_SERVER_ADDR=127.0.0.1:8848 \
  EAGLE_NACOS_NAMESPACE=public EAGLE_NACOS_GROUP=EAGLE_AI \
  "$EAGLE_MAVEN" -B -f backend/pom.xml -Dtest=NacosLiveConfigTest test
```

结果：`Tests run: 1, Failures: 0`，输出 `nacos.live promptsPresent=false runtimePresent=false`。
即：**真实服务端可读通**，两份配置尚未发布。测试只调用 `getConfig`，不含任何 `publishConfig`/`removeConfig`。

### 3.2 应用启动：启用但缺连接参数

`EAGLE_NACOS_ENABLED=true`，只给 `serverAddr` 不给 `namespace`，18080 内存库启动：

- 应用正常启动，未阻塞、未无限重试。
- 日志：`nacos.config bootstrap invalid: 启用但 serverAddr/namespace 缺失或超时越界`。
- `GET /api/platform/status` → `ai.config.connectionStatus = LOCAL_BOOTSTRAP_INVALID`，`promptsSource/runtimeSource = LOCAL`，`promptDeclaredVersion=local-v1`。
- 未把空 namespace 误连到 public。

### 3.3 应用启动：启用并连接真实 Nacos（public，只读）

`EAGLE_NACOS_NAMESPACE=public`，18080 内存库启动：

- 日志：`nacos.config empty dataId=eagle-ai-prompts.yaml group=EAGLE_AI` / `runtime.yaml`，随后 `EMPTY_CONFIG` 受控拒绝。
- `ai.config.connectionStatus = UP`（SDK 实际连上），`promptsSource/runtimeSource = LOCAL`（没有远端内容，继续用本地默认），`lastRejectedReason = EMPTY_CONFIG`。
- 功能验证：`POST /api/ai/nl/ask` → `provider=rule status=OK`，说明 Nacos 启用且无远端配置时业务照常可用。
- 状态响应中无 serverAddr/namespace/账号/密码/提示词正文。

## 4. 未完成项（需操作者在专用 Namespace 发布）

**未执行**，原因是本次约定不修改用户既有 Nacos 服务、不自动创建 Namespace、不自动发布配置：

- V1 → V2 → 坏配置 → 回滚 V1 的真实服务端端到端演练。
- 真实环境下的 `promptDeclaredVersion` 从 `prompt-v1` 变到 `prompt-v2`、`effectiveConfigVersion` 变化的现场截图。

替代证据（已在自动化测试中覆盖同样的状态迁移，见 `verification.md`）：

- `NacosConfigLifecycleTest`：V1 → V2（新请求 V2、在途 V1）→ 坏配置被拒 → 回滚 V1 版本可复现 → 断线保留 V2/回滚值不退回默认。
- `NacosSubscriberTest`：真实 API 调用序列（`getConfigAndSignListener`/`getConfig`/`removeListener`）、无 publish、初始同步竞态、连接失败降级。
- `RequestConfigPinningTest`：抓真实 HTTP 请求体，证明 prompt/temperature/max_tokens 随快照变化。

## 5. 操作者下一步（4 步）

1. 在 Nacos 控制台为本项目新建专用 Namespace（例如 `eagle-ai-dev`），记下 Namespace **ID**。
2. 在 `EAGLE_AI` 组按 `backend/src/main/resources/nacos-examples/` 的两份示例发布 V1。
3. 重启应用并带上 `EAGLE_NACOS_ENABLED=true`、`EAGLE_NACOS_SERVER_ADDR`、`EAGLE_NACOS_NAMESPACE=<ID>`。
4. 按 `publish-and-rollback.md` 第 3、4 节做 V1→V2→坏配置→回滚，观察 `/api/platform/status` 与 `/api/ai/runs` 的版本字段。

需要我代为在新专用 Namespace 发布并跑完整演练时，请明确授权（会在你的 Nacos 上新增一个 Namespace 与两份配置）。
