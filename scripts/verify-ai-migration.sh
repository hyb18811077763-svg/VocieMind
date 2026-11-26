#!/usr/bin/env bash
# 离线验收：后端测试 + 前端解析测试 + 前端构建。任一步失败立即非零退出。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MVN="${EAGLE_MAVEN:-}"
if [ -z "$MVN" ]; then
  if [ -x "/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn" ]; then
    MVN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn"
  else
    MVN="$(command -v mvn)"
  fi
fi
echo "== backend tests =="
"$MVN" -B -f "$ROOT/backend/pom.xml" test
echo "== frontend sse parser =="
node --test "$ROOT/frontend/test/aiStream.test.js"
echo "== frontend build =="
npm --prefix "$ROOT/frontend" run build
echo "== package =="
"$MVN" -B -f "$ROOT/backend/pom.xml" -DskipTests package
echo "OK"
