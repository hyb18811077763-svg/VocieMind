# 报告访问控制（生产身份 · 用户级 grant · 维护者审计）

面向 `backend/src/main/java/com/xiaomi/eagle/report/ReportAccessGuard.java` 的一份实施说明。目标是三件事：**认对身份**、**按对象授权**、**高风险操作留痕**。

---

## 1. 身份从哪来（顺序固定，先到先得）

| 顺序 | 来源 | 生效条件 | 说明 |
| --- | --- | --- | --- |
| 1 | `X-Admin-Token` | 与 `eagle.demo.admin-token` 相等且非空（没配时仅 demo 模式有内置演示口令） | 运维通道，跨范围可读；不代表可以为所欲为（见第 3 节） |
| 2 | `X-Authenticated-User` | **仅** `eagle.report.access.trust-gateway-header=true` | 网关注入的身份，开启后这是唯一可信来源，`X-User` 被完全忽略 |
| 3 | `X-User` | 名字在 `eagle.report.access.users` 白名单内 | 过渡期/演示用；**不在**白名单即 403，白名单为空即谁都不认 |

都没有 → **401**（不是 403，便于区分「没登录」与「登录了但越权」）。

请求头里出现 `?user=alice` 这类查询参数不参与身份判定，任何位置的自报身份都不能替代上面的三种来源。

### 网关模式下为什么必须拒绝「浏览器自带的同名头」

`X-Authenticated-User` 是一个普通 HTTP 头。如果后端能被公网直接访问，浏览器（或 curl）可以自己写一个 `X-Authenticated-User: alice` 就把身份伪造成 alice。后端**无法**从单个请求里区分「这个头是网关加的还是客户端自己加的」——这是 HTTP 的固有限制，不是实现缺陷。

因此有两条硬约束：

1. **网关必须剥离**客户端传入的 `X-Authenticated-User`（Nginx：`proxy_set_header X-Authenticated-User $authenticated_user;`，用变量覆盖而不是 `$http_x_authenticated_user`），只允许它自己写这个头；
2. **后端必须只对网关开放**：`eagle.report.access.require-gateway-proxy=true` 时，请求若没有 `X-Forwarded-For` / `X-Forwarded-Proto` / `X-Real-IP` 之一，视为「绕过网关直连」，直接 **403**。

**做不到这两条就不要打开 `trust-gateway-header`。** 只开 `trust-gateway-header` 而不做代理校验，等于把身份判定交给客户端，比不接网关更危险。

---

## 2. 授权单位是「数据集 + SKU 集合」

旧配置 `eagle.report.access.allowed-scope-keys` 只能表达「整个数据集」，同一数据集下的单品报告无法细分。新增的 `eagle.report.access.grants` 把授权下沉到 SKU：

```yaml
eagle:
  report:
    access:
      grants: "alice=ds:美妆:official|sku:7002,9601;bob=ds:美妆:official|sku:2001"
```

语法：

- `用户=块[;用户=块]...`，`;` 分用户，`=` 后是授权块；
- 块由若干 `ds:<数据集>[|sku:<SKU,SKU>]` 段组成，段与段之间用 `|` 分隔（多数据集）；
- **不写 `|sku:` 或写 `|sku:*`** = 整个数据集（全盘 + 所有单品）；
- 写了 `|sku:7002,9601` = 只有这两个单品；**同一数据集的其他 SKU 一律 403**。

判定顺序（`ReportAccessGuard.canReadScope`）：

1. 管理员口令身份 → 放行（跨范围）；
2. 该用户在 `grants` 里**有**任何条目 → **只**按 grant 判定，**不再**回退 `allowed-scope-keys`；
3. 该用户在 `grants` 里**没有任何**条目 → 回退 `allowed-scope-keys`（只比数据集）；
4. 两者都没有 → 拒绝，并在 403 正文里说明「尚未配置可读报告范围」。

规则 2 的意义：新限制不能被旧配置兜底绕过。线上先加 `grants`、确认行为正确，再清空 `allowed-scope-keys`。

### 全盘报告与单品报告

- `ds:美妆:official`（全盘）聚合了所有 SKU，包含未授权数据 → 只有**整个数据集**授权或 `sku:*` 才能读，仅有部分 SKU 的调用者读全盘报告返回 **403**；
- `ds:美妆:official|sku:2001`（单品）→ 需要该 SKU 在授权集合里。

### 列表接口

列表/按日期取单条都按同一套 `canReadScope` 过滤：只返回自己能看的版本，越权记录直接不出现在结果里（不是「出现但点开 403」——那本身就是信息泄露）。

### 越权与不存在的区别

越权、版本不存在、记录不存在统一 **403**，避免用 404/403 的差异枚举资源是否存在。

---

## 3. 文件补偿（`POST /api/reports/versions/{id}/file/retry`）

PDF 重建是**写操作**，风险高于读取，因此三重门：

1. 通过第 1 节的身份校验；
2. 命中 `eagle.report.access.maintainers`（逗号分隔）里的维护者；名单**为空 = 通道关闭**，此时连管理员口令也不能重建；
3. 目标版本落在自己的授权范围内（维护者 ≠ 全量数据权限）。

审计（`ReportAudit`）只记四要素：**操作者、目标版本、理由、时间**。

```
report audit event=file-retry operator=ops-zhang version=42 reason=补齐中文字体后重建 at=2026-11-26T09:44:12
```

- 不记 `X-Admin-Token`；
- 理由先脱敏再落日志：整段 `https?://…` → `<url>`，`token/password/ak/sk/signature/x-oss-*` 的值 → `<redacted>`，换行压平，最多 200 字符；
- 被拒也审计：`event=file-retry-denied`。

---

## 4. 配置项与默认值

| 配置项 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `eagle.report.access.require-auth` | `EAGLE_REPORT_ACCESS_REQUIRE_AUTH` | `true` | 关掉等于回到「无鉴权」；只在纯本机演示时临时用 |
| `eagle.report.access.users` | `EAGLE_REPORT_ACCESS_USERS` | 空 | 允许自报 `X-User` 的名字；**空 = 谁都不认**（fail-closed） |
| `eagle.report.access.grants` | `EAGLE_REPORT_ACCESS_GRANTS` | 空 | 用户 → 数据集 + SKU 集合，权威配置 |
| `eagle.report.access.allowed-scope-keys` | `EAGLE_REPORT_ACCESS_SCOPE_KEYS` | 空 | 旧的数据集级回退，仅在用户无 grant 条目时生效 |
| `eagle.report.access.maintainers` | `EAGLE_REPORT_ACCESS_MAINTAINERS` | 空 | 文件补偿维护者；**空 = 通道关闭** |
| `eagle.report.access.trust-gateway-header` | `EAGLE_REPORT_ACCESS_TRUST_GATEWAY` | `false` | 开启后只认 `X-Authenticated-User` |
| `eagle.report.access.require-gateway-proxy` | `EAGLE_REPORT_ACCESS_REQUIRE_PROXY` | `false` | 开启后无 `X-Forwarded-*` 的请求视为直连，403 |

推荐生产组合：

```bash
EAGLE_REPORT_ACCESS_TRUST_GATEWAY=true
EAGLE_REPORT_ACCESS_REQUIRE_PROXY=true
EAGLE_REPORT_ACCESS_USERS=                      # 留空：不接受自报身份
EAGLE_REPORT_ACCESS_GRANTS=alice=ds:美妆:official|sku:7002,9601;bob=ds:美妆:official|sku:2001
EAGLE_REPORT_ACCESS_MAINTAINERS=ops-zhang
```

本机最小演示组合（前端 `npm run dev` 已带 `VITE_DEMO_MODE=true`，会发 `X-User: demo`）：

```bash
EAGLE_DEMO_ENABLED=true                          # 允许内置演示口令
EAGLE_REPORT_ACCESS_USERS=demo                   # 允许自报 demo，且仅有 demo
EAGLE_REPORT_ACCESS_SCOPE_KEYS=ds:美妆:demo      # demo 能读的范围
```

不配 `EAGLE_REPORT_ACCESS_USERS` 的话，演示环境也会 403 —— 这是刻意的 fail-closed。

---

## 5. 前端

- 身份只在 `frontend/src/api/index.js` 的 `accessIdentityHeaders()` 里生成：有管理员口令 → `X-Admin-Token`；演示模式 → `X-User`；**其余情况什么都不带**（等网关注入）。
- 演示模式由 `VITE_DEMO_MODE`（`.env.development` 已置 `true`）或本机 `localStorage.eagle-demo-mode` 控制；生产构建不带演示身份。后端仍需 `eagle.demo.enabled=true` 且身份在授权配置里。
- `ReportCenter.vue` 对 401/403 走「鉴权结论」分支：原样展示后端返回的具体原因（哪个数据集、哪个 SKU），不当网络错误处理。

---

## 6. 测试

| 测试类 | 覆盖 |
| --- | --- |
| `ReportGatewayIdentityTest` | 网关身份 + 代理痕迹可读；直连无 `X-Forwarded-*` 403；伪造网关头 403；网关模式下 `X-User` 被忽略（401）；已撤销用户 403；网关身份仍受数据集限制；维护者直连 403 |
| `ReportAccessGrantTest` | 授权 SKU 正文/预览/下载 200；同数据集换 SKU 403（旧配置不兜底）；全盘需整库授权；数据集级授权覆盖全盘与单品；跨数据集 403；无 grant 回退旧配置；列表与按日期查询按 grant 过滤；查询串身份/过期签名无效；按 recordId 读同样受限；维护者越范围 403 |
| `ReportFileRetryMaintainerTest` | 普通用户 retry 403；管理员口令仍需维护者身份；审计四要素齐全且口令/签名脱敏；维护者越范围 403 |
| `ReportAccessFailClosedTest` | 空白名单 → 匿名 401、自报名字 403、有名字无范围 403（列表同样拒绝）；已撤销用户 403；空维护者名单 → 连管理员都不能 retry；内置演示口令不可用 |
