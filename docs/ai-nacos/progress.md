# N0～N7 进度

- [x] **N0 固化现状**：`baseline.md`（备份 8.9M、提示词真实调用点、动态读取点、测试基线 124 例）。真实实例只读确认写入 `integration-report.md`。
- [x] **N1 依赖、资源、安全解析**：`nacos-client:2.5.1`；`AiConfigParser` 严格校验（重复键/未知键/凭证/类型/范围/64KiB/8000 字符）；`default-prompts.yaml` 从现有有效提示词提取；示例两份；`AiConfigParserTest` 12 例。
- [x] **N2 原子快照与内容版本**：`AiConfigManager`（AtomicReference + 串行 apply）、规范 JSON SHA-256、`effectiveConfigVersion="nc1-"+24`、幂等/回滚/坏配置保留；`AiPromptComposer` 三段组装，协议不可删，占位符原样；`AiConfigSnapshotTest` 8 例。
- [x] **N3 只读订阅与降级**：`NacosAiConfigConfiguration`（`@ConditionalOnProperty`，enabled=false 不建客户端）、`NacosAiConfigSubscriber`（getConfigAndSignListener、单线程串行、初始同步防覆盖、close 移除监听）、受控 `CONNECT_FAILED`/`AUTH_FAILED`/`LOCAL_BOOTSTRAP_INVALID`；`NacosSubscriberTest` 4 例 + `ConfigDisabledBootstrapTest`。
- [x] **N4 贯通请求/模型/开关/预算**：`AiRunContext.config()`；`AgentScopeModelFactory.create(snapshot)`；`generateOptions` 用快照 temperature/maxTokens；`PlatformAiFacade` 请求级 provider/agentEnabled；`AiRunCoordinator` 从快照取预算/次数；`RequestConfigPinningTest`（抓请求体）+ `RuntimeRefreshTest` 4 例。
- [x] **N5 缓存/运行版本/状态**：`AiCacheStore.currentVersion(snapshot)` + 显式版本读写（无快照方法标 `@Deprecated`）；`AiDemoService`/`AiInsightService` 生成入口固定版本；`AiAgentRun` 新增 5 列；`GET /api/platform/status.ai.config`；`CacheSnapshotRaceTest`、`RuntimeCacheIsolationTest`、`NacosConfigLifecycleTest`。
- [ ] **N6 真实环境发布演练**：手册完成（`publish-and-rollback.md`）；真实实例只读联调完成（2.1.0 / 9848 / 两 Data ID 未发布）；**V1→V2→坏配置→回滚的真实服务端演练未执行**，缺专用 Namespace 与发布授权（见 `integration-report.md` §4/§5）。
- [x] **N7 全量回归与交付**：后端 162 例 / 0 失败 / 2 跳过；前端 5/5 + build；jar 107,435,006；README 环境变量与边界；`verification.md`。

## 遗留

1. 真实 Nacos 端到端发布演练（需授权在专用 Namespace 发布两份配置）。
2. 真实 DeepSeek 30 case 评测（`EAGLE_AI_LIVE_TEST=true`）。
3. 服务端升级到 3.x 后重验客户端兼容性。
