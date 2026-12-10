#!/usr/bin/env bash
# 模块化单体离线验收：后端全量测试 + 前端解析测试 + 前端构建 + 打 jar。
# 任一步失败立即非零退出。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

MVN="${EAGLE_MAVEN:-}"
if [[ -z "$MVN" ]]; then
  if [[ -x "$HOME/Maven/apache-maven-3.9.4/bin/mvn" ]]; then
    MVN="$HOME/Maven/apache-maven-3.9.4/bin/mvn"
  elif [[ -x "/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn" ]]; then
    MVN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn"
  else
    MVN="$(command -v mvn)"
  fi
fi

echo "== 1/4 backend tests (modular monolith) =="
"$MVN" -B -o -pl backend -am test

echo "== 2/4 frontend parser tests =="
(cd "$ROOT/frontend" && node --test tests/*.test.mjs)

echo "== 3/4 frontend build =="
(cd "$ROOT/frontend" && npm run build)

echo "== 4/4 package backend jar =="
"$MVN" -B -o -pl backend -am -DskipTests package

echo "OK: monolith verification passed"
