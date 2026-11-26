# 回滚说明

1. 停服务：`lsof -ti tcp:8080 -sTCP:LISTEN | xargs -r kill -9`（不要用不带 `-sTCP:LISTEN` 的写法）。
2. 恢复源码：解压 `../备份/mvp-agentscope迁移前-20261115-*.tgz` 到项目外目录，核对后覆盖 `backend/src`、`frontend/src`、`pom.xml`、`package.json`、根启动脚本与 `eagle-ai/`。
3. 新表 `ai_conversation` / `ai_conversation_message` / `ai_agent_run` 可保留（旧代码不读），不必清库；如需清理只删这三张表，不动评论、商品、统计与演示数据。
4. 恢复后旧版仍需要 Python 8100；新链路的会话/运行数据无法被旧版读取，属预期。
5. 备份不包含 `frontend/node_modules`、`backend/target`、`logs`，恢复后重新 `npm --prefix frontend install && npm --prefix frontend run build`。

## fix-v2 批次回滚（缺陷修复实施书）

1. 备份：`../备份/mvp-agentscope修复前-20261115-163205.tgz`（只读回滚点，未含 node_modules/target/logs/backend/data）。
2. 恢复 `backend/src`、`frontend/src`、`frontend/test` 后重新 `mvn -f backend/pom.xml -DskipTests package` 与 `npm --prefix frontend run build`。
3. 新增列 `ai_report_cache/ai_qa_cache/ai_explain_cache` 的 `engine_version/prompt_version/dataset_version` 为可空列，
   保留即可（旧代码忽略）；如需彻底回退，可 `alter table ... drop column`，但不清理业务数据。
4. 新增测试类与 `docs/ai-migration/fix-progress.md` 可保留，无需回滚数据库。
5. 不恢复 Python 到活动工程：本次修复没有重新引入 `eagle-ai` 或 8100 依赖。
