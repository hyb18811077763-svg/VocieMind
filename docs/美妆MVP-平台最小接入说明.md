# 美妆 MVP · 平台最小接入说明

这是在现有 MVP 上预留的最小平台架子，**不替换** 现有 H2 主库和 `/api/dashboard`、`/api/ai` 等演示接口。

## 做了什么

- 清洗库端口：按需连接已导入的 MySQL 库 `eagle_beauty_demo`，只读探测表数量。连不上时接口报未连接，应用仍可启动。
- AI 分析端口：统一 JSON 合同。默认 `provider=local`，只返回占位，不打模型。把 `EAGLE_PLATFORM_AI_PROVIDER` 设为 `python` 后，会把同一请求转到 FastAPI 的 `POST /v1/analyze`。
- 现有首页、看板、AI 简报路径保持原样。

## 新接口

- `GET /api/platform/status`：清洗库连通性 + 当前 AI 端口。
- `GET /api/platform/cleaned/summary`：content / product / category 数量。
- `POST /api/platform/ai/analyze`：预留分析合同。

请求示例：

```json
{
  "taskType": "INSIGHT",
  "scope": { "startDate": "2026-11-12", "endDate": "2026-11-12", "sku": "演示护肤精华A" },
  "facts": { "badRate": 15.54, "totalComments": 180 },
  "instruction": "只解释 facts 里的数字，不要重算"
}
```

Python 服务需实现：

- `GET /health`
- `POST /v1/analyze`，响应字段：`provider`、`status`、`headline`、`points`、`disclaimer`、`error`。

## 启动时需要的环境变量

不要把密码写进 `application.yml`。重启后端时注入：

```bash
export EAGLE_PLATFORM_DB_PASSWORD='你的MySQL密码'
# 可选
export EAGLE_PLATFORM_AI_PROVIDER=local
export EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100
```

然后按原方式打包并启动（`./build-local.sh` 会同时打前端；若只改了后端，可在 `backend` 目录执行 Maven `package` 再 `./start-local.sh`）。

验收：`GET /api/platform/status` 里 `cleanedDb.connected=true`，`ai.provider=local`；`POST /api/platform/ai/analyze` 返回 `status=STUB`。现有 `/api/dashboard/overview` 与 `GET /api/ai/reports` 行为不变。
