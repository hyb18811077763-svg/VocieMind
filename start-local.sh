#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAVA_BIN="${EAGLE_JAVA_HOME:+$EAGLE_JAVA_HOME/bin/}java"
if ! command -v "$JAVA_BIN" >/dev/null 2>&1; then echo '请先安装JDK17或以上，或设置EAGLE_JAVA_HOME'; exit 1; fi
JAR="$ROOT/backend/target/eagle-mvp-1.0.0.jar"
if [[ ! -f "$JAR" ]]; then echo '缺少jar，请先运行 build-local.sh'; exit 1; fi
cd "$ROOT/backend"
echo "启动鹰眼MVP：http://localhost:${PORT:-8080}，Control+C停止。不会停止其他进程。"
exec "$JAVA_BIN" -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8 -jar "$JAR" --server.port="${PORT:-8080}" "$@"
