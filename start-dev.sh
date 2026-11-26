#!/usr/bin/env bash
# 一键启动：后端 8080 + 前端 5173（macOS / Linux）
#
#   ./start-dev.sh          开发模式（Vite dev server + /api 代理）
#   ./start-dev.sh --prod   生产模式（构建前端并由后端 jar 一起托管，访问 8080）
#
# Java 解析顺序：
#   1) $EAGLE_JAVA_HOME/bin/java
#   2) macOS /usr/libexec/java_home -v 17
#   3) PATH 上的 java
#
# 就绪判定带身份校验，防止 8080/5173 被其他项目占用时误报成功：
#   后端 = HTTP 200 且 Content-Type 为 application/json
#   前端 = 页面包含 /src/main.js

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND="$HERE/backend"
FRONTEND="$HERE/frontend"
LOGS="$HERE/logs"
mkdir -p "$LOGS"

resolve_java() {
  if [[ -n "${EAGLE_JAVA_HOME:-}" && -x "${EAGLE_JAVA_HOME}/bin/java" ]]; then
    echo "${EAGLE_JAVA_HOME}/bin/java"
    return 0
  fi
  if [[ -x /usr/libexec/java_home ]]; then
    local home
    home="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
    if [[ -n "${home:-}" && -x "$home/bin/java" ]]; then
      echo "$home/bin/java"
      return 0
    fi
  fi
  if command -v java >/dev/null 2>&1; then
    command -v java
    return 0
  fi
  return 1
}

JAVA="$(resolve_java)" || {
  echo "[ERROR] 找不到 JDK。请安装 JDK 17，或设置 EAGLE_JAVA_HOME。"
  exit 1
}
echo "==> JAVA = $JAVA"
"$JAVA" -version 2>&1 | head -1 || true

PROD=0
[[ "${1:-}" == "--prod" ]] && PROD=1

echo "==> 停止旧进程"
"$HERE/stop-dev.sh" >/dev/null 2>&1 || true
sleep 1

JAR="$BACKEND/target/eagle-mvp-1.0.0.jar"
if [[ ! -f "$JAR" ]]; then
  echo "==> 未找到 jar，尝试构建"
  if [[ -x "$BACKEND/build.sh" ]]; then
    (cd "$BACKEND" && ./build.sh -B package -DskipTests)
  elif command -v mvn >/dev/null 2>&1; then
    (cd "$BACKEND" && mvn -B package -DskipTests)
  else
    echo "[ERROR] 没有 $JAR，且本机没有可用的 Maven 构建方式。"
    exit 1
  fi
fi

need_frontend_deps=0
if [[ ! -d "$FRONTEND/node_modules" ]]; then
  need_frontend_deps=1
elif [[ "$(uname -s)" == "Darwin" ]] && [[ ! -d "$FRONTEND/node_modules/@rollup/rollup-darwin-arm64" && ! -d "$FRONTEND/node_modules/@rollup/rollup-darwin-x64" ]]; then
  echo "==> 检测到前端依赖不是本机架构，重新安装"
  need_frontend_deps=1
elif [[ ! -x "$FRONTEND/node_modules/.bin/vite" ]]; then
  echo "==> vite 不可执行，重新安装前端依赖"
  need_frontend_deps=1
fi
if [[ "$need_frontend_deps" == "1" ]]; then
  echo "==> 安装前端依赖"
  (cd "$FRONTEND" && rm -rf node_modules package-lock.json && npm install)
fi

if [[ "$PROD" == "1" ]]; then
  echo "==> 构建前端"
  (cd "$FRONTEND" && npm run build)
  echo "==> 启动后端（同时托管前端）"
  (cd "$BACKEND" && nohup "$JAVA" -Dfile.encoding=UTF-8 -jar "$JAR" > "$LOGS/backend.log" 2>&1 &)
else
  echo "==> 启动后端"
  (cd "$BACKEND" && nohup "$JAVA" -Dfile.encoding=UTF-8 -jar "$JAR" > "$LOGS/backend.log" 2>&1 &)
  echo "==> 启动前端（Vite dev server）"
  (cd "$FRONTEND" && nohup npm run dev > "$LOGS/frontend.log" 2>&1 &)
fi

echo "==> 等待后端就绪，带身份校验...（首次启动要种子演示数据，可能需一两分钟）"
OK=0
for _ in $(seq 1 150); do
  CT=$(curl -s -m 3 -o /dev/null -w '%{http_code} %{content_type}' http://localhost:8080/api/dashboard/overview 2>/dev/null || true)
  if [[ "$CT" == 200\ application/json* ]]; then OK=1; break; fi
  sleep 3
done
if [[ "$OK" != "1" ]]; then
  echo "    [ERROR] 后端 450 秒内未就绪，或 8080 被其他项目占用（校验: 200 + application/json）"
  echo "            日志: $LOGS/backend.log"
  lsof -nP -iTCP:8080 -sTCP:LISTEN 2>/dev/null || true
  tail -n 40 "$LOGS/backend.log" 2>/dev/null || true
  exit 1
fi
echo "    后端已就绪 http://localhost:8080 - 身份校验通过"

if [[ "$PROD" != "1" ]]; then
  echo "==> 等待前端就绪，带身份校验..."
  OK=0
  for _ in $(seq 1 30); do
    if curl -s -m 3 http://localhost:5173/ 2>/dev/null | grep -q "/src/main.js"; then OK=1; break; fi
    sleep 3
  done
  if [[ "$OK" != "1" ]]; then
    echo "    [WARN] 前端 90 秒内未就绪，或 5173 页面不是本项目 - 日志: $LOGS/frontend.log"
    lsof -nP -iTCP:5173 -sTCP:LISTEN 2>/dev/null || true
    tail -n 40 "$LOGS/frontend.log" 2>/dev/null || true
  else
    echo "    前端已就绪 http://localhost:5173 - 身份校验通过"
  fi
  echo "==> 访问 http://localhost:5173"
  if command -v open >/dev/null 2>&1; then
    open "http://localhost:5173" >/dev/null 2>&1 || true
  fi
else
  echo "==> 访问 http://localhost:8080"
  if command -v open >/dev/null 2>&1; then
    open "http://localhost:8080" >/dev/null 2>&1 || true
  fi
fi

echo "==> 日志目录：$LOGS"
