# 美妆 MVP · 平台接入续作说明

日期：2026-11-13
范围：在已落地的 `com.xiaomi.eagle.platform` 最小架子上补 P0-A / P0-C。数据起伏重分布与首页轮播不在本文范围。

## 1. 这次补了什么

### P0-A 清洗库只读统计（默认关闭）

- 新端口 `platform/cleaned/CleanedStatsPort`，实现 `MysqlCleanedStatsPort`
  - `overview` / `trend`（day、week、month）/ `skuRanking` / `categoryRanking`
  - 直连 `eagle_beauty_demo`，**只读**，不设 Spring 主数据源，不进连接池
  - SQL 固定 `channel = 'ALL'`，避免 ALL + OWN 双算（否则会变成 8042 / 1080 / 1678）
  - PSI、好评率、差评率统一走 `Metrics`，口径与 H2 完全一致；`industryAvgPsi` 取窗口内各 SKU PSI 平均值
- `StatisticsService` 加开关：`eagle.platform.cleaned-db.stats-source` = `h2`（默认）/ `mysql`
  - 只有 `mysql` 时才改读清洗库，现有 `/api/dashboard/overview|trend|ranking` 响应形状不变
  - 开关值不是 h2/mysql 时返回业务错误，不静默按 h2 跑
  - MySQL 读失败、缺密码时返回明确业务错误，**不退回 H2 数字**
  - 清洗库只有日/SKU/品类三个维度：关键词、标签、情感、渠道、品牌筛选会返回明确不支持提示
  - 商品/品类筛选仍接受前端现有的 `productId` / `categoryId`（H2 id），内部映射成中文名再查清洗库
- `GET /api/platform/status` 新增 `statsSource` 字段

### P0-B 评论级数据不切库（明确不做）

`content` 表只有 id、channel、sku_id、published_at、quality_level、analysis_status、stats_eligible 等元数据，
没有正文、没有按条情感、没有按条标签。因此：

- `/api/search/comments`、分析页焦点标签、AI 简报原话引用仍读 H2 / jsonl
- 没有为「切库完整」编造任何评论，也没有覆盖 `demo/beauty/01-results.jsonl`
- 正式契约的正文若在 Mongo/ES，本机尚未导入，本次不做

### P0-C Python AI 最小服务

`python-ai/`：`app.py`（FastAPI）、`requirements.txt`、`README.md`

- `GET /health`、`POST /v1/analyze`，请求/响应字段与 `AnalyzeRequest` / `AnalyzeResponse` 一致
- 当前规则模板：所有数字直接引用 `facts`，不做加减乘除；`facts` 缺 `totalComments` 时返回 `NO_DATA`
- 预留 `call_model()` 作为以后接大模型的唯一改动点，密钥只从环境变量读
- 服务未启动时 Java 侧返回 `status=UNAVAILABLE`，现有 `/api/ai` 不受影响

## 2. 启动

```bash
# Python（默认 127.0.0.1:8100）
cd python-ai && python3 app.py

# Java：默认仍读 H2，只把平台 AI 端口指向 python
export EAGLE_PLATFORM_AI_PROVIDER=python
export EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100
export EAGLE_PLATFORM_DB_PASSWORD=...   # 只用于清洗库探测/统计，不写进仓库
./start-local.sh
```

要看板统计改读清洗库，再加一条：

```bash
export EAGLE_PLATFORM_STATS_SOURCE=mysql
```

不设或设为 `h2` 时与改前完全一致。

## 3. 验收结果（2026-11-13）

`stats-source=mysql`，全区间 2026-10-15～2026-11-13：

| 项 | 接口返回 | 文档预期 |
| --- | --- | --- |
| 评论量 | 5400 | 5400 |
| 好评 / 中评 / 差评 | 4021 / 540 / 839 | 4021 / 540 / 839 |
| PSI | 65.47 | ≈65.47 |
| 好评率 / 差评率 | 74.46% / 15.54% | ≈74.46% / ≈15.54% |

- 精华A 2026-11-12：30 / 9 / 3 / 18，差评率 60.0%，PSI -33.33，与文档一致
- 品类排行：护肤精华 1800（PSI 62.1）、粉底液 1800（67.16）、口红 1800（67.16），合计 5400，未双算
- `/api/search/comments` 仍从 H2 返回正文
- `stats-source=h2`：overview 5400 / 4021 / 540 / 839 / PSI 65.47，与改造前一致；`GET /api/ai/reports` 仍命中缓存
- 缺 `EAGLE_PLATFORM_DB_PASSWORD` 且 `stats-source=mysql`：`400 清洗库统计缺少 EAGLE_PLATFORM_DB_PASSWORD，已拒绝连接（不退回 H2 数字）`
- 关键词筛选在 mysql 模式下：`400 清洗库统计模式暂不支持关键词筛选…`
- Python 未启动：`provider=python, status=UNAVAILABLE, error=…ConnectException`；启动后同一接口 `status=OK`

> 注意：`eagle_beauty_demo` 里仍是重分布之前的均匀数据（每周 1260 条），本次按要求没有写入清洗库。
> H2 演示库是重分布后的新数据，所以同一周在两个模式下数字会不同，这是预期差异，不是 bug。

## 4. 未做（P1 及以后）

- 预警扫描改读 `product_psi_acc` + `alert_rule`（涉及与 H2 预警记录的一致性，先不动）
- `AiDemoService` 改走 `AiAnalyzerPort`（需要显式的按报告类型开关，默认行为必须不变）
- 评论正文/标签/搜索切库（等待正式正文库导入）
